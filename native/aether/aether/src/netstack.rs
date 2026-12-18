use std::collections::HashMap;
use std::collections::HashSet;
use std::collections::VecDeque;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
// AETHER-APP-PATCH netstack-184-restore
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;

use smoltcp::iface::{Config, Interface, SocketHandle, SocketSet};
use smoltcp::phy::{Checksum, Device, DeviceCapabilities, Medium, RxToken, TxToken};
use smoltcp::socket::{tcp, udp};
use smoltcp::time::Instant;
use smoltcp::wire::{HardwareAddress, IpAddress, IpCidr, IpEndpoint, Ipv4Address, Ipv6Address};
use tokio::sync::{mpsc, oneshot};

use crate::error::{AetherError, Result};

#[derive(Debug, thiserror::Error)]
pub enum NetstackError {
    #[error("netstack closed")]
    Closed,
    #[error("netstack dropped")]
    Dropped,
    #[error("{0}")]
    Connection(String),
    #[error("bad ipv4 {0}")]
    BadIpv4(String),
    #[error("bad ipv6 {0}")]
    BadIpv6(String),
}

fn tcp_rx_buf() -> usize {
    crate::sysprofile::netstack_tcp_rx_buf_bytes()
}

fn tcp_tx_buf() -> usize {
    crate::sysprofile::netstack_tcp_tx_buf_bytes()
}

fn udp_buf() -> usize {
    crate::sysprofile::netstack_udp_buf_bytes()
}

fn udp_meta() -> usize {
    match crate::sysprofile::tuning().tier {
        crate::sysprofile::Tier::Low => 32,
        crate::sysprofile::Tier::Medium => 64,
        crate::sysprofile::Tier::High => 128,
    }
}

fn app_queue() -> usize {
    crate::sysprofile::channel_capacity()
}

const MAX_INGEST_PER_TICK: usize = 512;
const MAX_RECV_CHUNKS: usize = 128;

// AETHER-APP-PATCH netstack-184-restore: restored from 1.8.4. 1.9's rewrite
// of this file reverted the run loop to one `biased` select with inbound
// first (see [run]), which is the exact shape of two separate, previously
// fixed field bugs: a saturated download starving the upload path and new
// flows entirely (the "ping 2000, nothing opens" report), and a single
// black-holed flow pinning a GLOBAL deferred queue so every other flow froze
// behind it. Both fixes are restored below (MAX_APP_INGEST_PER_TICK onward,
// and [Backlog]); see MODIFICATIONS.md.
const MAX_APP_INGEST_PER_TICK: usize = 512;
const MAX_CMD_PER_TICK: usize = 64;

const STARVATION_REPORT_AFTER: std::time::Duration = std::time::Duration::from_secs(2);
const STARVATION_REPORT_GAP: std::time::Duration = std::time::Duration::from_secs(10);
const STARVATION_MIN_INBOUND: usize = 32;

const BACKPRESSURE_RETRY: std::time::Duration = std::time::Duration::from_millis(2);
const DROP_REPORT_STEP: usize = 512;
const MAX_IDLE_TICK: std::time::Duration = std::time::Duration::from_millis(250);

/// How often the data plane reports itself. See the telemetry block in [run].
const TELEMETRY_INTERVAL: std::time::Duration = std::time::Duration::from_secs(15);
/// Delay before the FIRST telemetry line, so a short reproduction still gets
/// at least one report.
const TELEMETRY_FIRST: std::time::Duration = std::time::Duration::from_secs(2);

/// Informational only (telemetry line in [run]) - how big the backlog is
/// allowed to look before it is worth a human's attention. Nothing is ever
/// evicted or refused because of this number; see [Backlog].
const MAX_BACKLOG_BYTES: usize = 512 * 1024;

/// How long a flow may hold queued bytes without ONE of them being
/// acknowledged before it is declared dead. This is the DRAINAGE signal
/// (has `send_queue()` gone down), the only one in this stack that requires
/// the far end to have actually received something - a flow whose peer went
/// silent keeps *accepting* bytes into its send buffer, and therefore keeps
/// looking healthy under [TCP_WEDGE_TIMEOUT] alone, until that buffer is
/// 100% full.
const TCP_DRAIN_STALL_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(8);
/// When a non-draining flow starts being reported, well before it is reset.
const TCP_DRAIN_STALL_WARN: std::time::Duration = std::time::Duration::from_secs(3);

/// Per-flow uplink admission: bounds how much unacknowledged app data may be
/// inside this process on behalf of one flow, in TIME rather than in bytes -
/// a fixed byte bound cannot know the rate, so it is either too tight for a
/// fast flow or (at the rate a congested mobile uplink actually sustains)
/// several seconds of standing queue in front of every other flow sharing the
/// tunnel. `sent` is written only by the app side and `acked`/`cap`/`closed`
/// only by the netstack task, so relaxed atomics are enough.
pub struct FlowCredit {
    sent: AtomicU64,
    acked: AtomicU64,
    cap: AtomicUsize,
    closed: AtomicBool,
}

impl FlowCredit {
    fn new() -> Self {
        Self {
            sent: AtomicU64::new(0),
            acked: AtomicU64::new(0),
            cap: AtomicUsize::new(MIN_FLOW_QUEUE_BYTES),
            closed: AtomicBool::new(false),
        }
    }

    /// Bytes in flight for this flow: still in the channel, in `pending`, or
    /// in the socket's send buffer unacknowledged.
    fn outstanding(&self) -> u64 {
        self.sent
            .load(Ordering::Relaxed)
            .saturating_sub(self.acked.load(Ordering::Relaxed))
    }

    fn budget(&self) -> usize {
        self.cap.load(Ordering::Relaxed)
    }

    /// Netstack side, once per service pass.
    fn publish(&self, acked: u64, cap: usize) {
        if acked > self.acked.load(Ordering::Relaxed) {
            self.acked.store(acked, Ordering::Relaxed);
        }
        self.cap
            .store(cap.max(MIN_FLOW_QUEUE_BYTES), Ordering::Relaxed);
    }

    fn close(&self) {
        self.closed.store(true, Ordering::Relaxed);
    }

    /// App side. Returns once this flow may add `len` more bytes. Never
    /// refuses and never reorders a TCP stream - only makes the writer WAIT,
    /// which is the one thing that reaches the uploading application.
    async fn reserve(&self, len: usize) {
        let deadline = std::time::Instant::now() + CREDIT_WAIT_MAX;
        loop {
            if self.closed.load(Ordering::Relaxed) {
                break;
            }
            let out = self.outstanding();
            // `out == 0` stops a single oversized chunk deadlocking against
            // its own budget: an empty pipe always accepts one write.
            if out == 0 || out.saturating_add(len as u64) <= self.budget() as u64 {
                break;
            }
            if std::time::Instant::now() >= deadline {
                break;
            }
            tokio::time::sleep(CREDIT_WAIT_STEP).await;
        }
        self.sent.fetch_add(len as u64, Ordering::Relaxed);
    }
}

/// Floor for the per-flow uplink budget, so a flow that has not measured its
/// rate yet - or is genuinely slow - can still keep a congestion window full.
const MIN_FLOW_QUEUE_BYTES: usize = 48 * 1024;
/// How often a flow's drain rate is re-estimated from acknowledged bytes.
const RATE_SAMPLE_WINDOW: std::time::Duration = std::time::Duration::from_millis(500);
/// How much app-to-network queue, in time, one flow's budget may hold.
const UPLINK_QUEUE_BUDGET: std::time::Duration = std::time::Duration::from_millis(500);
/// Poll step used by a writer that is over budget.
const CREDIT_WAIT_STEP: std::time::Duration = std::time::Duration::from_millis(2);
/// Ceiling on one admission wait, so a flow whose accounting is somehow stuck
/// degrades to "queue it anyway" instead of parking a task for good.
const CREDIT_WAIT_MAX: std::time::Duration = std::time::Duration::from_secs(20);
/// Window over which repeated drain stalls on one flow are counted.
const STALL_FLAP_WINDOW: std::time::Duration = std::time::Duration::from_secs(60);
/// Drain stalls inside [STALL_FLAP_WINDOW] before a flow is reset even though
/// each individual stall recovered on its own - "it recovered" is not worth
/// preserving when it keeps happening.
const STALL_FLAP_LIMIT: u32 = 2;

/// Outbound packets held back when the WireGuard writer is momentarily
/// behind. Anything past this is dropped, which is what a real link does
/// when its queue is full.
const MAX_TX_RETAINED: usize = 256;
/// Hard cap on the device's outbound queue, in packets. `transmit()` is
/// gated at this; `receive()` must always hand out a tx token or inbound
/// processing (and ACKs) stall, so this throttles only what WE send, never
/// acknowledgements. See [StackDevice::transmit].
const MAX_DEVICE_TX: usize = 64;
const MAX_DEVICE_TX_HARD: usize = MAX_TX_RETAINED;

const ORPHAN_LINGER: std::time::Duration = std::time::Duration::from_secs(10);

fn max_tcp_pending() -> usize {
    tcp_rx_buf().saturating_mul(2).max(64 * 1024)
}

// AETHER-APP-PATCH netstack-184-restore: default restored from 60s back to
// 15s. 1.8.4's `tcp_dead_peer_timeout()` deliberately derives the dead-peer
// timeout as 6x this value (90s), measured against upstream's 3x default; 1.9
// silently dropped the dedicated dead-peer field and inlined a plain 3x at
// the call site (see `handle_cmd`'s `OpenTcp` arm), which combined with this
// keepalive default being quadrupled meant probes fire 4x less often AND a
// truly dead peer takes 180s to notice instead of 90s. See [tcp_dead_peer_timeout].
pub(crate) fn tcp_keepalive() -> std::time::Duration {
    let secs = crate::settings::var("AETHER_TCP_KEEPALIVE_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .map(|v| v.min(86_400))
        .unwrap_or(15);
    std::time::Duration::from_secs(secs)
}

/// AETHER-APP-PATCH netstack-184-restore: restored from 1.8.4. Upstream
/// derives its dead-peer timeout as 3x the keepalive; this project's is 6x by
/// measurement (15s keepalive / 90s dead-peer), so the ratio is preserved
/// when the keepalive is overridden rather than the absolute number.
fn tcp_dead_peer_timeout() -> std::time::Duration {
    tcp_keepalive().saturating_mul(6)
}

fn tcp_connect_timeout() -> std::time::Duration {
    let secs = crate::settings::var("AETHER_TCP_CONNECT_SECS")
        .ok()
        .and_then(|v| v.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .map(|v| v.min(86_400))
        .unwrap_or(30);
    std::time::Duration::from_secs(secs)
}

fn smol_duration(duration: std::time::Duration) -> smoltcp::time::Duration {
    smoltcp::time::Duration::from_millis(duration.as_millis().min(u64::MAX as u128) as u64)
}

#[derive(Debug, Clone, Copy)]
struct TcpLimits {
    connect: std::time::Duration,
    keepalive: std::time::Duration,
    // AETHER-APP-PATCH netstack-184-restore
    dead_peer: std::time::Duration,
    orphan_linger: std::time::Duration,
}

impl TcpLimits {
    fn from_env() -> Self {
        Self {
            connect: tcp_connect_timeout(),
            keepalive: tcp_keepalive(),
            // AETHER-APP-PATCH netstack-184-restore
            dead_peer: tcp_dead_peer_timeout(),
            orphan_linger: ORPHAN_LINGER,
        }
    }
}

type OpenTcpResp = oneshot::Sender<std::result::Result<TcpConn, String>>;
type OpenUdpResp = oneshot::Sender<std::result::Result<UdpConn, String>>;

pub struct StackDevice {
    rx: VecDeque<Vec<u8>>,
    tx: VecDeque<Vec<u8>>,
    mtu: usize,
    // AETHER-APP-PATCH netstack-184-restore: restored from 1.8.4. Without
    // gating `transmit()`, this device advertised an infinite, zero-latency
    // link to smoltcp: every segment CUBIC handed it was accepted instantly
    // and accounted as sent, so the controller never saw the loss or delay
    // produced by the real bottleneck one queue further down (the WireGuard
    // writer), and opened its window to the maximum. `tx_stalls` is the
    // HEALTHY counter (backpressure reached smoltcp, the segment stayed in
    // the socket buffer where the controller can still see it); `tx_shed` is
    // the unhealthy one (loss the controller cannot observe) and should stay
    // at zero.
    tx_stalls: usize,
    tx_shed: usize,
    tx_peak: usize,
}

impl StackDevice {
    fn new(mtu: usize) -> Self {
        Self {
            rx: VecDeque::new(),
            tx: VecDeque::new(),
            mtu,
            tx_stalls: 0,
            tx_shed: 0,
            tx_peak: 0,
        }
    }
}

pub struct StackRxToken(Vec<u8>);
pub struct StackTxToken<'a>(&'a mut VecDeque<Vec<u8>>);

impl RxToken for StackRxToken {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(&self.0)
    }
}

impl<'a> TxToken for StackTxToken<'a> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let mut buf = vec![0u8; len];
        let r = f(&mut buf);
        self.0.push_back(buf);
        r
    }
}

impl Device for StackDevice {
    type RxToken<'a> = StackRxToken;
    type TxToken<'a> = StackTxToken<'a>;

    fn receive(&mut self, _t: Instant) -> Option<(Self::RxToken<'_>, Self::TxToken<'_>)> {
        let pkt = self.rx.pop_front()?;
        Some((StackRxToken(pkt), StackTxToken(&mut self.tx)))
    }

    fn transmit(&mut self, _t: Instant) -> Option<Self::TxToken<'_>> {
        // AETHER-APP-PATCH netstack-184-restore: refusing here (instead of
        // unconditionally handing out a token) is what makes this a real
        // link - smoltcp keeps the segment in the socket's send buffer and
        // retries on the next poll, so CUBIC's in-flight accounting stays
        // truthful. Note the asymmetry with `receive()` above, which still
        // always hands out a token: this throttles what WE send, never
        // acknowledgements.
        self.tx_peak = self.tx_peak.max(self.tx.len());
        if self.tx.len() >= MAX_DEVICE_TX {
            self.tx_stalls = self.tx_stalls.saturating_add(1);
            return None;
        }
        Some(StackTxToken(&mut self.tx))
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut caps = DeviceCapabilities::default();
        caps.medium = Medium::Ip;
        caps.max_transmission_unit = self.mtu;
        caps.checksum.ipv4 = Checksum::Tx;
        caps.checksum.tcp = Checksum::Tx;
        caps.checksum.udp = Checksum::Tx;
        caps
    }
}

pub enum Cmd {
    OpenTcp {
        dst: SocketAddr,
        resp: OpenTcpResp,
        // AETHER-APP-PATCH netstack-184-restore: see [StackHandle::open_tcp_carrier].
        carrier: bool,
    },
    OpenUdp {
        resp: OpenUdpResp,
    },
    SetAddrs {
        v4: Option<(Ipv4Addr, u8)>,
        v6: Option<(Ipv6Addr, u8)>,
    },
}

pub enum DataIn {
    Tcp(usize, Vec<u8>),
    TcpClose(usize),
    Udp(usize, SocketAddr, Vec<u8>),
    UdpClose(usize),
}

pub struct TcpConn {
    pub id: usize,
    pub from_stack: mpsc::Receiver<Vec<u8>>,
    data_in: mpsc::Sender<DataIn>,
    split: bool,
    // AETHER-APP-PATCH netstack-184-restore: see [FlowCredit].
    credit: Arc<FlowCredit>,
}

impl TcpConn {
    pub async fn send(&self, data: Vec<u8>) -> Result<()> {
        // AETHER-APP-PATCH netstack-184-restore: the one line that bounds the
        // upload path. Everything downstream of here is a queue; this decides
        // how much of one there may be, in time, per flow.
        self.credit.reserve(data.len()).await;
        self.data_in
            .send(DataIn::Tcp(self.id, data))
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::TcpClose(self.id)).await;
    }

    pub fn into_split(mut self) -> (TcpSender, mpsc::Receiver<Vec<u8>>) {
        self.split = true;
        (
            TcpSender {
                id: self.id,
                data_in: self.data_in.clone(),
                // AETHER-APP-PATCH netstack-184-restore
                credit: self.credit.clone(),
            },
            std::mem::replace(&mut self.from_stack, {
                let (_tx, rx) = mpsc::channel(1);
                rx
            }),
        )
    }
}

impl Drop for TcpConn {
    fn drop(&mut self) {
        if !self.split {
            let _ = self.data_in.try_send(DataIn::TcpClose(self.id));
        }
    }
}

pub struct TcpSender {
    id: usize,
    data_in: mpsc::Sender<DataIn>,
    // AETHER-APP-PATCH netstack-184-restore
    credit: Arc<FlowCredit>,
}

impl TcpSender {
    pub async fn send(&self, data: Vec<u8>) -> Result<()> {
        // AETHER-APP-PATCH netstack-184-restore: see TcpConn::send.
        self.credit.reserve(data.len()).await;
        self.data_in
            .send(DataIn::Tcp(self.id, data))
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::TcpClose(self.id)).await;
    }
}

impl Drop for TcpSender {
    fn drop(&mut self) {
        let _ = self.data_in.try_send(DataIn::TcpClose(self.id));
    }
}

pub struct UdpConn {
    pub id: usize,
    pub from_stack: mpsc::Receiver<(SocketAddr, Vec<u8>)>,
    data_in: mpsc::Sender<DataIn>,
    split: bool,
}

impl UdpConn {
    pub async fn send_to(&self, dst: SocketAddr, data: Vec<u8>) -> Result<()> {
        self.data_in
            .send(DataIn::Udp(self.id, dst, data))
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::UdpClose(self.id)).await;
    }

    pub fn into_split(mut self) -> (UdpSender, mpsc::Receiver<(SocketAddr, Vec<u8>)>) {
        self.split = true;
        (
            UdpSender {
                id: self.id,
                data_in: self.data_in.clone(),
            },
            std::mem::replace(&mut self.from_stack, {
                let (_tx, rx) = mpsc::channel(1);
                rx
            }),
        )
    }
}

impl Drop for UdpConn {
    fn drop(&mut self) {
        if !self.split {
            let _ = self.data_in.try_send(DataIn::UdpClose(self.id));
        }
    }
}

pub struct UdpSender {
    id: usize,
    data_in: mpsc::Sender<DataIn>,
}

impl UdpSender {
    pub async fn send_to(&self, dst: SocketAddr, data: Vec<u8>) -> Result<()> {
        self.data_in
            .send(DataIn::Udp(self.id, dst, data))
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))
    }

    pub async fn close(&self) {
        let _ = self.data_in.send(DataIn::UdpClose(self.id)).await;
    }
}

impl Drop for UdpSender {
    fn drop(&mut self) {
        let _ = self.data_in.try_send(DataIn::UdpClose(self.id));
    }
}

#[derive(Clone)]
pub struct StackHandle {
    cmd_tx: mpsc::Sender<Cmd>,
}

impl StackHandle {
    pub async fn open_tcp(&self, dst: SocketAddr) -> Result<TcpConn> {
        let (resp_tx, resp_rx) = oneshot::channel();
        self.cmd_tx
            .send(Cmd::OpenTcp {
                dst,
                resp: resp_tx,
                carrier: false,
            })
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))?;
        resp_rx
            .await
            .map_err(|_| AetherError::from(NetstackError::Dropped))?
            .map_err(|reason| NetstackError::Connection(reason).into())
    }

    /// Like [Self::open_tcp], for a flow that CARRIES another tunnel (the
    /// inner hop of masque-in-masque, dialled through the outer tunnel's own
    /// netstack). AETHER-APP-PATCH netstack-184-restore: restored from
    /// 1.8.4, where this distinction already existed (as "1.4.0 MIM fix",
    /// issue #67) - an inner MIM hop's liveness is owned by its own h2
    /// keepalive, not by this outer-stack TCP flow directly carrying it, so
    /// the drain-stall/wedge reaper below must never reset it on its own
    /// judgement. `relay.rs`'s `spawn_tcp_forwarder` (the MIM inner-hop
    /// forwarder, the only caller) was updated to call this instead of
    /// `open_tcp` - without that change, restoring the reaper here would have
    /// reintroduced the exact MIM-session-torn-down-by-the-reaper regression
    /// 1.8.4 fixed.
    pub async fn open_tcp_carrier(&self, dst: SocketAddr) -> Result<TcpConn> {
        let (resp_tx, resp_rx) = oneshot::channel();
        self.cmd_tx
            .send(Cmd::OpenTcp {
                dst,
                resp: resp_tx,
                carrier: true,
            })
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))?;
        resp_rx
            .await
            .map_err(|_| AetherError::from(NetstackError::Dropped))?
            .map_err(|reason| NetstackError::Connection(reason).into())
    }

    pub async fn open_udp(&self) -> Result<UdpConn> {
        let (resp_tx, resp_rx) = oneshot::channel();
        self.cmd_tx
            .send(Cmd::OpenUdp { resp: resp_tx })
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))?;
        resp_rx
            .await
            .map_err(|_| AetherError::from(NetstackError::Dropped))?
            .map_err(|reason| NetstackError::Connection(reason).into())
    }

    pub async fn set_addrs(
        &self,
        v4: Option<(Ipv4Addr, u8)>,
        v6: Option<(Ipv6Addr, u8)>,
    ) -> Result<()> {
        self.cmd_tx
            .send(Cmd::SetAddrs { v4, v6 })
            .await
            .map_err(|_| AetherError::from(NetstackError::Closed))
    }
}

struct TcpState {
    handle: SocketHandle,
    to_app: mpsc::Sender<Vec<u8>>,
    from_stack_rx: Option<mpsc::Receiver<Vec<u8>>>,
    connect_resp: Option<OpenTcpResp>,
    connect_deadline: std::time::Instant,
    pending: Vec<u8>,
    established: bool,
    half_closed: bool,
    orphaned_at: Option<std::time::Instant>,
    aborted: bool,
    // AETHER-APP-PATCH netstack-184-restore: see [StackHandle::open_tcp_carrier].
    carrier: bool,
    // AETHER-APP-PATCH netstack-184-restore: drain-stall detection (the
    // per-connection block in [service_tcp] that uses the fields below) and
    // the uplink admission gate (see [FlowCredit]).
    /// Last time ANYTHING moved for this flow in either direction - a fresh
    /// socket.send() accepted, a byte read out of the socket's recv buffer,
    /// or the socket making any other forward progress. Currently
    /// informational only: the acting signal is drainage (see
    /// `last_drain`/`drain_warned` below and [TCP_DRAIN_STALL_TIMEOUT]), not a
    /// blanket idle timeout, since a merely-idle-but-healthy connection (a
    /// long-poll, an idle SSH-like session) touches neither direction for
    /// long stretches without being broken.
    last_progress: std::time::Instant,
    /// `send_queue()` as of the last pass, to tell "draining" from "stuck".
    send_queue_high: usize,
    /// Cumulative bytes ever handed to this socket's send buffer.
    accepted_total: usize,
    /// `accepted_total` as of the last time the send queue was observed to
    /// go down - i.e. the peer actually acknowledged something.
    acked_high: usize,
    last_drain: std::time::Instant,
    drain_warned: bool,
    credit: Arc<FlowCredit>,
    rate_mark: std::time::Instant,
    rate_base: usize,
    /// Bytes/sec, smoothed. Drives this flow's own [FlowCredit] budget.
    drain_rate: f64,
    uplink_budget: usize,
    outstanding_peak: u64,
    pending_peak: usize,
    send_queue_peak: usize,
    /// Drain stalls that recovered on their own, counted inside
    /// [STALL_FLAP_WINDOW]; see [STALL_FLAP_LIMIT].
    stall_count: u32,
    stall_mark: std::time::Instant,
}

struct UdpState {
    handle: SocketHandle,
    to_app: mpsc::Sender<(SocketAddr, Vec<u8>)>,
}

pub struct NetStack {
    iface: Interface,
    device: StackDevice,
    sockets: SocketSet<'static>,
    tcp_conns: HashMap<usize, TcpState>,
    udp_conns: HashMap<usize, UdpState>,
    next_id: usize,
    next_port: u16,
    data_in_tx: mpsc::Sender<DataIn>,
    tcp_limits: TcpLimits,
}

fn strip_cidr(s: &str) -> &str {
    match s.split_once('/') {
        Some((ip, _)) => ip,
        None => s,
    }
}

fn to_ip_address(ip: IpAddr) -> IpAddress {
    match ip {
        IpAddr::V4(v4) => IpAddress::Ipv4(v4),
        IpAddr::V6(v6) => IpAddress::Ipv6(v6),
    }
}

fn to_ip_endpoint(addr: SocketAddr) -> IpEndpoint {
    IpEndpoint::new(to_ip_address(addr.ip()), addr.port())
}

fn cidr_prefix(s: &str) -> Option<u8> {
    s.split_once('/').and_then(|(_, p)| p.parse().ok())
}

fn parse_v4(s: &str) -> Result<Option<(Ipv4Addr, u8)>> {
    if s.is_empty() {
        return Ok(None);
    }
    let ip: Ipv4Addr = strip_cidr(s)
        .parse()
        .map_err(|_| AetherError::from(NetstackError::BadIpv4(s.to_string())))?;
    Ok(Some((ip, cidr_prefix(s).unwrap_or(32))))
}

fn parse_v6(s: &str) -> Result<Option<(Ipv6Addr, u8)>> {
    if s.is_empty() {
        return Ok(None);
    }
    let ip: Ipv6Addr = strip_cidr(s)
        .parse()
        .map_err(|_| AetherError::from(NetstackError::BadIpv6(s.to_string())))?;
    Ok(Some((ip, cidr_prefix(s).unwrap_or(128))))
}

fn routable_prefix_v4(p: u8) -> u8 {
    if p >= 31 {
        24
    } else {
        p
    }
}

fn routable_prefix_v6(p: u8) -> u8 {
    if p >= 127 {
        64
    } else {
        p
    }
}

fn apply_addrs(iface: &mut Interface, v4: Option<(Ipv4Addr, u8)>, v6: Option<(Ipv6Addr, u8)>) {
    iface.update_ip_addrs(|addrs| {
        addrs.clear();
        if let Some((ip, p)) = v4 {
            let _ = addrs.push(IpCidr::new(IpAddress::Ipv4(ip), routable_prefix_v4(p)));
        }
        if let Some((ip, p)) = v6 {
            let _ = addrs.push(IpCidr::new(IpAddress::Ipv6(ip), routable_prefix_v6(p)));
        }
    });

    if let Some((ip, _)) = v4 {
        let o = ip.octets();
        let host = if o[3] == 1 { 2 } else { 1 };
        let gw = Ipv4Address::new(o[0], o[1], o[2], host);
        let _ = iface.routes_mut().add_default_ipv4_route(gw);
    }
    if let Some((ip, _)) = v6 {
        let mut o = ip.octets();
        o[15] = if o[15] == 1 { 2 } else { 1 };
        let _ = iface
            .routes_mut()
            .add_default_ipv6_route(Ipv6Address::from(o));
    }
}

type AddrPair = (Option<(Ipv4Addr, u8)>, Option<(Ipv6Addr, u8)>);

fn current_addrs(iface: &Interface) -> AddrPair {
    let mut v4 = None;
    let mut v6 = None;
    for cidr in iface.ip_addrs() {
        match cidr {
            IpCidr::Ipv4(c) => v4 = Some((c.address(), c.prefix_len())),
            IpCidr::Ipv6(c) => v6 = Some((c.address(), c.prefix_len())),
        }
    }
    (v4, v6)
}

fn endpoint_to_socketaddr(ep: IpEndpoint) -> SocketAddr {
    let ip = match ep.addr {
        IpAddress::Ipv4(v4) => IpAddr::V4(v4),
        IpAddress::Ipv6(v6) => IpAddr::V6(v6),
    };
    SocketAddr::new(ip, ep.port)
}

pub fn spawn(
    ipv4: &str,
    ipv6: &str,
    mtu: usize,
    inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
) -> Result<StackHandle> {
    spawn_with_limits(
        ipv4,
        ipv6,
        mtu,
        inbound_rx,
        outbound_tx,
        TcpLimits::from_env(),
    )
}

fn spawn_with_limits(
    ipv4: &str,
    ipv6: &str,
    mtu: usize,
    inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
    tcp_limits: TcpLimits,
) -> Result<StackHandle> {
    let mut device = StackDevice::new(mtu);

    let config = Config::new(HardwareAddress::Ip);
    let mut iface = Interface::new(config, &mut device, Instant::now());

    let v4 = parse_v4(ipv4)?;
    let v6 = parse_v6(ipv6)?;
    apply_addrs(&mut iface, v4, v6);

    let (cmd_tx, cmd_rx) = mpsc::channel(256);
    let (data_in_tx, data_in_rx) = mpsc::channel(app_queue());

    let stack = NetStack {
        iface,
        device,
        sockets: SocketSet::new(Vec::new()),
        tcp_conns: HashMap::new(),
        udp_conns: HashMap::new(),
        next_id: 1,
        next_port: 49152,
        data_in_tx: data_in_tx.clone(),
        tcp_limits,
    };

    tokio::spawn(run(stack, cmd_rx, data_in_rx, inbound_rx, outbound_tx));

    Ok(StackHandle { cmd_tx })
}

fn alloc_port(p: &mut u16) -> u16 {
    let port = *p;
    *p = if port >= 65000 { 49152 } else { port + 1 };
    port
}

// AETHER-APP-PATCH netstack-184-restore: restored from 1.8.4. See the long
// comment above [MAX_APP_INGEST_PER_TICK] for why a single, flow-agnostic
// `VecDeque<DataIn>` is the wrong shape: once ANY one flow's write is
// deferred (its TCP send buffer momentarily full, or the flow not yet
// established), a FIFO queue blocks every datagram queued behind it,
// including ones belonging to completely unrelated, healthy flows. `Backlog`
// keeps one queue PER FLOW instead, so a wedged flow only ever blocks
// itself.
struct Backlog {
    queues: HashMap<usize, VecDeque<DataIn>>,
    /// Round-robin order of flows that currently have queued data. A flow is
    /// added here the first time it gets a queue and removed once its queue
    /// is empty again; see [drain_backlog].
    order: VecDeque<usize>,
}

impl Backlog {
    fn new() -> Self {
        Self {
            queues: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn is_empty(&self) -> bool {
        self.queues.is_empty()
    }

    fn len(&self) -> usize {
        self.queues.values().map(|q| q.len()).sum()
    }

    fn flow_id(d: &DataIn) -> usize {
        match d {
            DataIn::Tcp(id, _) | DataIn::TcpClose(id) => *id,
            DataIn::Udp(id, _, _) | DataIn::UdpClose(id) => *id,
        }
    }

    fn push(&mut self, d: DataIn) {
        let id = Self::flow_id(&d);
        let is_new = !self.queues.contains_key(&id);
        self.queues.entry(id).or_default().push_back(d);
        if is_new {
            self.order.push_back(id);
        }
    }
}

/// Queue an item that could not be handled immediately. Thin wrapper over
/// [Backlog::push] kept as its own function so the call sites in [run] read
/// the same as the drain side ([drain_backlog]).
fn ingest(backlog: &mut Backlog, d: DataIn) {
    backlog.push(d);
}

/// Drains every flow's backlog a little, instead of draining one flow to
/// completion before moving to the next - the latter is still fair across
/// passes of the outer loop (each flow gets a turn every pass), but doing
/// one flow per pass is what the fairness bugs this restores were actually
/// about: a flow that is NOT stuck just drains in one pass, and only a flow
/// that IS stuck (true backpressure, or not yet established) leaves anything
/// behind for the next pass - it never blocks any other flow's turn.
fn drain_backlog(s: &mut NetStack, backlog: &mut Backlog) {
    let flows: Vec<usize> = backlog.order.iter().copied().collect();
    for id in flows {
        if let Some(q) = backlog.queues.get_mut(&id) {
            while let Some(d) = q.pop_front() {
                if let Some(back) = try_handle_data(s, d) {
                    q.push_front(back);
                    break;
                }
            }
            if q.is_empty() {
                backlog.queues.remove(&id);
            }
        }
    }
    backlog.order.retain(|id| backlog.queues.contains_key(id));
}

/// Budgeted command drain: handles what's already queued (plus up to
/// `MAX_CMD_PER_TICK` more via `try_recv`) and returns `(handled_any,
/// channel_closed)`. Called every pass, unconditionally - see [run].
fn drain_cmds(s: &mut NetStack, cmd_rx: &mut mpsc::Receiver<Cmd>) -> (bool, bool) {
    let mut handled = false;
    let mut n = 0;
    while n < MAX_CMD_PER_TICK {
        match cmd_rx.try_recv() {
            Ok(cmd) => {
                handle_cmd(s, cmd);
                handled = true;
                n += 1;
            }
            Err(mpsc::error::TryRecvError::Empty) => break,
            Err(mpsc::error::TryRecvError::Disconnected) => return (handled, true),
        }
    }
    (handled, false)
}

/// Budgeted inbound (downlink) drain, mirroring [drain_cmds]. Bounding this
/// at `MAX_INGEST_PER_TICK` per pass - rather than draining the channel to
/// empty - is what stops a saturated download from starving the uplink and
/// command drains below it in the same pass.
fn drain_inbound(s: &mut NetStack, inbound_rx: &mut mpsc::Receiver<Vec<u8>>) -> (bool, bool) {
    let mut handled = false;
    let mut n = 0;
    while n < MAX_INGEST_PER_TICK {
        match inbound_rx.try_recv() {
            Ok(pkt) => {
                s.device.rx.push_back(pkt);
                handled = true;
                n += 1;
            }
            Err(mpsc::error::TryRecvError::Empty) => break,
            Err(mpsc::error::TryRecvError::Disconnected) => return (handled, true),
        }
    }
    (handled, false)
}

/// Budgeted uplink drain. Unlike 1.9's removed version, this is never gated
/// on the backlog being empty - that gate was the direct cause of the
/// "saturated download starves uploads/new connections" bug, since the
/// companion `biased` `select!` tried `inbound_rx` first every single time.
fn drain_app_data(
    s: &mut NetStack,
    data_in_rx: &mut mpsc::Receiver<DataIn>,
    backlog: &mut Backlog,
) -> (bool, bool) {
    let mut handled = false;
    let mut n = 0;
    while n < MAX_APP_INGEST_PER_TICK {
        match data_in_rx.try_recv() {
            Ok(d) => {
                if let Some(back) = try_handle_data(s, d) {
                    ingest(backlog, back);
                }
                handled = true;
                n += 1;
            }
            Err(mpsc::error::TryRecvError::Empty) => break,
            Err(mpsc::error::TryRecvError::Disconnected) => return (handled, true),
        }
    }
    (handled, false)
}

async fn run(
    mut s: NetStack,
    mut cmd_rx: mpsc::Receiver<Cmd>,
    mut data_in_rx: mpsc::Receiver<DataIn>,
    mut inbound_rx: mpsc::Receiver<Vec<u8>>,
    outbound_tx: mpsc::Sender<Vec<u8>>,
) -> Result<()> {
    // AETHER-APP-PATCH netstack-184-restore: `Backlog` replaces the flat,
    // single-queue `deferred: VecDeque<DataIn>` 1.9 used for every flow's
    // overflow - see [Backlog] for why that shape pins every flow behind
    // whichever one is wedged.
    let mut backlog = Backlog::new();
    let mut tx_dropped: usize = 0;
    let mut next_drop_report: usize = DROP_REPORT_STEP;

    // AETHER-APP-PATCH netstack-184-restore: diagnostic-only telemetry and a
    // non-acting starvation check (logs, never resets anything) - restored
    // because the fairness bugs this fix targets are exactly the kind that
    // "mostly" don't happen and are hard to see again once fixed; a quiet
    // counter is cheap insurance against the next regression in this file.
    let loop_start = std::time::Instant::now();
    let mut last_telemetry = loop_start;
    let mut backlog_stuck_since: Option<std::time::Instant> = None;
    let mut last_starvation_report: Option<std::time::Instant> = None;

    loop {
        let now = Instant::now();
        let poll_outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            s.iface.poll(now, &mut s.device, &mut s.sockets);
        }));
        if poll_outcome.is_err() {
            s.device.rx.clear();
            s.device.tx.clear();
        }
        let tcp_busy = service_tcp(&mut s);
        let udp_busy = service_udp(&mut s);
        let dropped = flush_tx(&mut s, &outbound_tx);

        if dropped > 0 {
            tx_dropped = tx_dropped.saturating_add(dropped);
            if tx_dropped >= next_drop_report {
                next_drop_report = tx_dropped + DROP_REPORT_STEP;
                log::debug!("[netstack] dropped {tx_dropped} outbound packets under pressure");
            }
        }

        // AETHER-APP-PATCH netstack-184-restore: all three sources are
        // drained, budgeted, EVERY pass, in a fixed order that favors none of
        // them past its own budget - this (plus removing the `biased`
        // select's inbound-first preference below) is what actually restores
        // non-starvation. `drain_app_data` in particular is no longer gated
        // on the backlog being empty.
        let (cmd_handled, cmds_closed) = drain_cmds(&mut s, &mut cmd_rx);
        let (inbound_handled, inbound_closed) = drain_inbound(&mut s, &mut inbound_rx);
        let (app_handled, data_in_closed) = drain_app_data(&mut s, &mut data_in_rx, &mut backlog);
        drain_backlog(&mut s, &mut backlog);

        if cmds_closed || inbound_closed || data_in_closed {
            return Ok(());
        }

        // Diagnostic only: report (never act on) a backlog that has stayed
        // non-trivial for a while, which is what the starvation bug looked
        // like in the field before this fix.
        if backlog.len() >= STARVATION_MIN_INBOUND {
            let since = *backlog_stuck_since.get_or_insert(now_std());
            if now_std().duration_since(since) >= STARVATION_REPORT_AFTER
                && last_starvation_report
                    .is_none_or(|t| now_std().duration_since(t) >= STARVATION_REPORT_GAP)
            {
                log::warn!(
                    "[netstack] uplink backlog has held {} queued datagram(s) across {} flow(s) for over {:?} - a flow may be wedged",
                    backlog.len(),
                    backlog.order.len(),
                    STARVATION_REPORT_AFTER
                );
                last_starvation_report = Some(now_std());
            }
        } else {
            backlog_stuck_since = None;
        }

        if now_std().duration_since(loop_start) >= TELEMETRY_FIRST
            && now_std().duration_since(last_telemetry) >= TELEMETRY_INTERVAL
        {
            last_telemetry = now_std();
            log::debug!(
                "[netstack] telemetry: tcp={} udp={} backlog_bytes~={} tx_stalls={} tx_shed={} tx_peak={}",
                s.tcp_conns.len(),
                s.udp_conns.len(),
                backlog.len().saturating_mul(1500).min(MAX_BACKLOG_BYTES * 64),
                s.device.tx_stalls,
                s.device.tx_shed,
                s.device.tx_peak,
            );
        }

        let busy = tcp_busy
            || udp_busy
            || !backlog.is_empty()
            || cmd_handled
            || inbound_handled
            || app_handled;

        let delay = if busy {
            Some(BACKPRESSURE_RETRY)
        } else {
            let polled = s
                .iface
                .poll_delay(Instant::now(), &s.sockets)
                .map(|d| std::time::Duration::from_micros(d.total_micros()));

            if s.tcp_conns.is_empty() && s.udp_conns.is_empty() {
                polled
            } else {
                Some(polled.map_or(MAX_IDLE_TICK, |d| d.min(MAX_IDLE_TICK)))
            }
        };

        // AETHER-APP-PATCH netstack-184-restore: no `biased` here. The
        // per-pass `try_recv` budgets above already give every source a
        // turn regardless of which branch this `select!` happens to wake
        // on; this just blocks until there is MORE work, or `delay` elapses.
        // Each branch still only pulls a single item (the budgeted drains
        // above do the bulk work) so none of them can starve the others by
        // itself.
        tokio::select! {
            maybe = inbound_rx.recv() => {
                match maybe {
                    Some(pkt) => s.device.rx.push_back(pkt),
                    None => return Ok(()),
                }
            }

            maybe = cmd_rx.recv() => {
                match maybe {
                    Some(cmd) => handle_cmd(&mut s, cmd),
                    None => return Ok(()),
                }
            }

            maybe = data_in_rx.recv() => {
                match maybe {
                    Some(d) => {
                        if let Some(back) = try_handle_data(&mut s, d) {
                            ingest(&mut backlog, back);
                        }
                    }
                    None => return Ok(()),
                }
            }

            _ = sleep_opt(delay) => {}
        }
    }
}

fn now_std() -> std::time::Instant {
    std::time::Instant::now()
}

async fn sleep_opt(delay: Option<std::time::Duration>) {
    match delay {
        Some(d) => tokio::time::sleep(d).await,
        None => std::future::pending::<()>().await,
    }
}

fn handle_cmd(s: &mut NetStack, cmd: Cmd) {
    match cmd {
        Cmd::OpenTcp {
            dst,
            resp,
            // AETHER-APP-PATCH netstack-184-restore: see [StackHandle::open_tcp_carrier].
            carrier,
        } => {
            let rx_buf = tcp::SocketBuffer::new(vec![0u8; tcp_rx_buf()]);
            let tx_buf = tcp::SocketBuffer::new(vec![0u8; tcp_tx_buf()]);
            let mut socket = tcp::Socket::new(rx_buf, tx_buf);
            socket.set_nagle_enabled(false);
            let keepalive = s.tcp_limits.keepalive;
            socket.set_keep_alive(Some(smol_duration(keepalive)));
            // AETHER-APP-PATCH netstack-184-restore: use the dedicated
            // dead-peer timeout (6x keepalive, see [tcp_dead_peer_timeout])
            // instead of an inline 3x that silently fell back to upstream's
            // ratio.
            socket.set_timeout(Some(smol_duration(s.tcp_limits.dead_peer)));
            // AETHER-APP-PATCH netstack-184-restore: restored from 1.8.4
            // ("1.2.8-r4 THE ROOT CAUSE" in that file's history) - without a
            // congestion controller here, smoltcp's TCP sender has no slow
            // start and no reduction on loss, so it answers congestion by
            // retransmitting harder. `socket-tcp-cubic` is already enabled in
            // Cargo.toml for this smoltcp version; only this call site was
            // missing.
            socket.set_congestion_control(tcp::CongestionControl::Cubic);

            let local_port = alloc_port(&mut s.next_port);
            let remote = to_ip_endpoint(dst);

            if let Err(e) = socket.connect(s.iface.context(), remote, local_port) {
                let _ = resp.send(Err(format!("connect: {e:?}")));
                return;
            }

            let handle = s.sockets.add(socket);
            let id = s.next_id;
            s.next_id += 1;

            let (to_app_tx, to_app_rx) = mpsc::channel(app_queue());
            let now = std::time::Instant::now();

            s.tcp_conns.insert(
                id,
                TcpState {
                    handle,
                    to_app: to_app_tx,
                    from_stack_rx: Some(to_app_rx),
                    connect_resp: Some(resp),
                    connect_deadline: now + s.tcp_limits.connect,
                    pending: Vec::new(),
                    established: false,
                    half_closed: false,
                    orphaned_at: None,
                    aborted: false,
                    // AETHER-APP-PATCH netstack-184-restore
                    carrier,
                    last_progress: now,
                    send_queue_high: 0,
                    accepted_total: 0,
                    acked_high: 0,
                    last_drain: now,
                    drain_warned: false,
                    credit: Arc::new(FlowCredit::new()),
                    rate_mark: now,
                    rate_base: 0,
                    drain_rate: 0.0,
                    uplink_budget: MIN_FLOW_QUEUE_BYTES,
                    outstanding_peak: 0,
                    pending_peak: 0,
                    send_queue_peak: 0,
                    stall_count: 0,
                    stall_mark: now,
                },
            );
        }
        Cmd::OpenUdp { resp } => {
            let rx_meta = vec![udp::PacketMetadata::EMPTY; udp_meta()];
            let tx_meta = vec![udp::PacketMetadata::EMPTY; udp_meta()];
            let rx_buf = udp::PacketBuffer::new(rx_meta, vec![0u8; udp_buf()]);
            let tx_buf = udp::PacketBuffer::new(tx_meta, vec![0u8; udp_buf()]);
            let mut socket = udp::Socket::new(rx_buf, tx_buf);

            let local_port = alloc_port(&mut s.next_port);
            if let Err(e) = socket.bind(local_port) {
                let _ = resp.send(Err(format!("bind: {e:?}")));
                return;
            }

            let handle = s.sockets.add(socket);
            let id = s.next_id;
            s.next_id += 1;

            let (to_app_tx, to_app_rx) = mpsc::channel(app_queue());
            s.udp_conns.insert(
                id,
                UdpState {
                    handle,
                    to_app: to_app_tx,
                },
            );

            let conn = UdpConn {
                id,
                from_stack: to_app_rx,
                data_in: s.data_in_tx.clone(),
                split: false,
            };
            let _ = resp.send(Ok(conn));
        }
        Cmd::SetAddrs { v4, v6 } => {
            let (current_v4, current_v6) = current_addrs(&s.iface);
            apply_addrs(&mut s.iface, v4.or(current_v4), v6.or(current_v6));
            log::info!("netstack addresses synchronized from edge capsule");
        }
    }
}

/// Returns `Some(d)` when the datagram must be deferred (TCP pending full).
fn try_handle_data(s: &mut NetStack, d: DataIn) -> Option<DataIn> {
    match d {
        DataIn::Tcp(id, data) => {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                let max = max_tcp_pending();
                if st.pending.len() >= max {
                    return Some(DataIn::Tcp(id, data));
                }
                let space = max - st.pending.len();
                if data.len() <= space {
                    st.pending.extend_from_slice(&data);
                } else {
                    st.pending.extend_from_slice(&data[..space]);
                    return Some(DataIn::Tcp(id, data[space..].to_vec()));
                }
            }
            None
        }
        DataIn::TcpClose(id) => {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.half_closed = true;
            }
            None
        }
        DataIn::Udp(id, dst, data) => {
            if let Some(st) = s.udp_conns.get(&id) {
                let sock = s.sockets.get_mut::<udp::Socket>(st.handle);
                let _ = sock.send_slice(&data, to_ip_endpoint(dst));
            }
            None
        }
        DataIn::UdpClose(id) => {
            if let Some(st) = s.udp_conns.remove(&id) {
                s.sockets.remove(st.handle);
            }
            None
        }
    }
}

fn service_tcp(s: &mut NetStack) -> bool {
    let mut backpressured = false;
    let ids: Vec<usize> = s.tcp_conns.keys().copied().collect();
    let now = std::time::Instant::now();

    for id in ids {
        let handle = match s.tcp_conns.get(&id) {
            Some(st) => st.handle,
            None => continue,
        };

        if s.tcp_conns[&id].aborted {
            s.sockets.remove(handle);
            s.tcp_conns.remove(&id);
            continue;
        }

        let state = s.sockets.get_mut::<tcp::Socket>(handle).state();
        let data_in_tx = s.data_in_tx.clone();

        let connected = matches!(state, tcp::State::Established | tcp::State::CloseWait);
        if !s.tcp_conns[&id].established && connected {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.established = true;
                if let (Some(resp), Some(rx)) = (st.connect_resp.take(), st.from_stack_rx.take()) {
                    let conn = TcpConn {
                        id,
                        from_stack: rx,
                        data_in: data_in_tx.clone(),
                        split: false,
                        // AETHER-APP-PATCH netstack-184-restore: see [FlowCredit].
                        credit: st.credit.clone(),
                    };
                    let _ = resp.send(Ok(conn));
                }
            }
        }

        if !s.tcp_conns[&id].established
            && matches!(state, tcp::State::Closed | tcp::State::TimeWait)
        {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                if let Some(resp) = st.connect_resp.take() {
                    let _ = resp.send(Err("connection refused".into()));
                }
            }
            s.sockets.remove(handle);
            s.tcp_conns.remove(&id);
            continue;
        }

        if !s.tcp_conns[&id].established {
            let st = s.tcp_conns.get_mut(&id).unwrap();
            let abandoned = st.connect_resp.as_ref().is_none_or(|resp| resp.is_closed());
            if abandoned || now >= st.connect_deadline {
                if let Some(resp) = st.connect_resp.take() {
                    let _ = resp.send(Err("connection timed out".into()));
                }
                s.sockets.remove(handle);
                s.tcp_conns.remove(&id);
            }
            continue;
        }

        {
            let socket = s.sockets.get_mut::<tcp::Socket>(handle);
            if socket.can_send() {
                let st = s.tcp_conns.get_mut(&id).unwrap();
                if !st.pending.is_empty() {
                    let sent = socket.send_slice(&st.pending).unwrap_or(0);
                    if sent > 0 {
                        st.pending.drain(0..sent);
                        if st.pending.len() * 4 < st.pending.capacity() {
                            st.pending
                                .shrink_to(max_tcp_pending().min(st.pending.capacity()));
                        }
                        st.accepted_total = st.accepted_total.saturating_add(sent);
                    }
                }
                st.pending_peak = st.pending_peak.max(st.pending.len());
            }
        }

        // AETHER-APP-PATCH netstack-184-restore: per-flow drain-stall
        // detection and [FlowCredit] budget publishing, restored from
        // 1.8.4. The acting signal is DRAINAGE - `send_queue()` on the
        // socket going down - not mere idleness: a flow with an empty send
        // queue is healthy no matter how long it has been quiet (a
        // long-poll, an idle SSH-like session), so only a flow with
        // NON-EMPTY, NON-SHRINKING `send_queue()` is ever a candidate, and
        // a `carrier` flow (the MIM inner-hop forwarder, see
        // [StackHandle::open_tcp_carrier]) is never acted on here at all -
        // its liveness belongs to its own h2 keepalive, not to this reaper.
        {
            let send_queue = s.sockets.get_mut::<tcp::Socket>(handle).send_queue();
            let st = s.tcp_conns.get_mut(&id).unwrap();

            // Snapshot "did it drain THIS pass" before `send_queue_high` is
            // overwritten below - both the drain/stall bookkeeping and the
            // acked-bytes estimate need the OLD high-water mark.
            let drained_this_pass = send_queue == 0 || send_queue < st.send_queue_high;

            if drained_this_pass {
                st.last_drain = now;
                st.drain_warned = false;
                if st.stall_count > 0 && now.duration_since(st.stall_mark) >= STALL_FLAP_WINDOW {
                    st.stall_count = 0;
                }
                st.acked_high = st.accepted_total.saturating_sub(send_queue);
            }
            st.send_queue_high = send_queue;
            st.send_queue_peak = st.send_queue_peak.max(send_queue);

            // Rough per-flow drain-rate estimate, re-sampled every
            // [RATE_SAMPLE_WINDOW], that feeds this flow's own [FlowCredit]
            // budget (in time, not a fixed byte count - see [FlowCredit]).
            let elapsed = now.duration_since(st.rate_mark);
            if elapsed >= RATE_SAMPLE_WINDOW {
                let drained = st.acked_high.saturating_sub(st.rate_base) as f64;
                let secs = elapsed.as_secs_f64().max(0.001);
                st.drain_rate = drained / secs;
                st.rate_mark = now;
                st.rate_base = st.acked_high;
            }
            st.uplink_budget = ((st.drain_rate * UPLINK_QUEUE_BUDGET.as_secs_f64()) as usize)
                .max(MIN_FLOW_QUEUE_BYTES);
            st.credit.publish(st.acked_high as u64, st.uplink_budget);
            st.outstanding_peak = st.outstanding_peak.max(st.credit.outstanding());

            if !st.carrier && send_queue > 0 {
                let stalled_for = now.duration_since(st.last_drain);
                // AETHER-APP-PATCH netstack-184-restore: a flow that has
                // already flapped (stalled and recovered on its own)
                // [STALL_FLAP_LIMIT] times within [STALL_FLAP_WINDOW] is
                // reset at the WARN threshold instead of waiting out the
                // full timeout again - "it recovered" stops being worth
                // preserving once it keeps happening.
                let flapping = st.stall_count >= STALL_FLAP_LIMIT;
                let reset_at = if flapping {
                    TCP_DRAIN_STALL_WARN
                } else {
                    TCP_DRAIN_STALL_TIMEOUT
                };
                if stalled_for >= TCP_DRAIN_STALL_WARN && !st.drain_warned {
                    st.drain_warned = true;
                    log::warn!(
                        "[netstack] flow {id} has not drained {send_queue} queued byte(s) in {:?}{}",
                        stalled_for,
                        if flapping { " (repeat offender)" } else { "" }
                    );
                }
                if stalled_for >= reset_at {
                    log::warn!(
                        "[netstack] flow {id} wedged ({send_queue} undrained byte(s) for {:?}); resetting",
                        stalled_for
                    );
                    st.stall_count = st.stall_count.saturating_add(1);
                    st.stall_mark = now;
                    st.credit.close();
                    drop(st);
                    s.sockets.get_mut::<tcp::Socket>(handle).abort();
                    if let Some(st) = s.tcp_conns.get_mut(&id) {
                        st.aborted = true;
                    }
                    continue;
                }
            }
        }

        {
            let pending_empty = s.tcp_conns[&id].pending.is_empty();
            let half = s.tcp_conns[&id].half_closed;
            if half && pending_empty {
                s.sockets.get_mut::<tcp::Socket>(handle).close();
            }
        }

        let to_app = s.tcp_conns[&id].to_app.clone();
        let mut app_gone = false;
        let mut delivered = 0;

        while delivered < MAX_RECV_CHUNKS {
            let permit = match to_app.try_reserve() {
                Ok(permit) => permit,
                Err(mpsc::error::TrySendError::Full(())) => {
                    backpressured = true;
                    break;
                }
                Err(mpsc::error::TrySendError::Closed(())) => {
                    app_gone = true;
                    break;
                }
            };

            let socket = s.sockets.get_mut::<tcp::Socket>(handle);
            if !socket.can_recv() {
                break;
            }
            let chunk = match socket.recv(|buf| {
                let v = buf.to_vec();
                (v.len(), v)
            }) {
                Ok(v) if !v.is_empty() => v,
                _ => break,
            };
            permit.send(chunk);
            delivered += 1;
        }

        if app_gone {
            let st = s.tcp_conns.get_mut(&id).unwrap();
            let socket = s.sockets.get_mut::<tcp::Socket>(handle);
            let orphaned_at = *st.orphaned_at.get_or_insert(now);
            if socket.can_recv() || now.duration_since(orphaned_at) >= s.tcp_limits.orphan_linger {
                if socket.state() != tcp::State::Closed {
                    socket.abort();
                }
                st.aborted = true;
                continue;
            }
            socket.close();
        }

        let st_state = s.sockets.get_mut::<tcp::Socket>(handle).state();
        if matches!(st_state, tcp::State::CloseWait) {
            s.sockets.get_mut::<tcp::Socket>(handle).close();
        }
        if matches!(st_state, tcp::State::TimeWait) {
            if let Some(st) = s.tcp_conns.get_mut(&id) {
                st.pending.clear();
                st.pending.shrink_to_fit();
            }
        }
        if matches!(st_state, tcp::State::Closed | tcp::State::TimeWait)
            && s.tcp_conns[&id].established
        {
            if s.sockets.get_mut::<tcp::Socket>(handle).can_recv() {
                backpressured = true;
            } else {
                s.sockets.remove(handle);
                s.tcp_conns.remove(&id);
            }
        }
    }

    backpressured
}

fn service_udp(s: &mut NetStack) -> bool {
    let mut backpressured = false;
    let ids: Vec<usize> = s.udp_conns.keys().copied().collect();

    for id in ids {
        let handle = match s.udp_conns.get(&id) {
            Some(st) => st.handle,
            None => continue,
        };

        let to_app = s.udp_conns[&id].to_app.clone();
        let mut delivered = 0;
        let mut app_gone = false;

        while delivered < MAX_RECV_CHUNKS {
            let permit = match to_app.try_reserve() {
                Ok(permit) => permit,
                Err(mpsc::error::TrySendError::Full(())) => {
                    backpressured = true;
                    break;
                }
                Err(mpsc::error::TrySendError::Closed(())) => {
                    app_gone = true;
                    break;
                }
            };

            let socket = s.sockets.get_mut::<udp::Socket>(handle);
            if !socket.can_recv() {
                break;
            }
            match socket.recv() {
                Ok((data, meta)) => {
                    permit.send((endpoint_to_socketaddr(meta.endpoint), data.to_vec()));
                    delivered += 1;
                }
                Err(_) => break,
            }
        }

        if app_gone {
            if let Some(st) = s.udp_conns.remove(&id) {
                s.sockets.remove(st.handle);
            }
        }
    }

    backpressured
}

fn flush_tx(s: &mut NetStack, outbound_tx: &mpsc::Sender<Vec<u8>>) -> usize {
    let mut dropped = 0;
    while let Some(pkt) = s.device.tx.pop_front() {
        match outbound_tx.try_send(pkt) {
            Ok(()) => {}
            Err(mpsc::error::TrySendError::Full(_)) => dropped += 1,
            Err(mpsc::error::TrySendError::Closed(_)) => break,
        }
    }
    // AETHER-APP-PATCH netstack-184-restore: telemetry only - this is loss
    // the device-level backpressure gate in `transmit()` cannot see (it only
    // throttles how fast packets enter `device.tx`; this is them leaving it
    // into a downstream channel that is itself full).
    if dropped > 0 {
        s.device.tx_shed = s.device.tx_shed.saturating_add(dropped);
    }
    dropped
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration as StdDuration;

    fn udp_ip_packet(payload_len: usize) -> Vec<u8> {
        let total = 20 + 8 + payload_len;
        let mut pkt = vec![0u8; total];
        pkt[0] = 0x45;
        pkt[2] = (total >> 8) as u8;
        pkt[3] = (total & 0xff) as u8;
        pkt[8] = 64;
        pkt[9] = 17;
        pkt[12..16].copy_from_slice(&[10, 0, 0, 9]);
        pkt[16..20].copy_from_slice(&[198, 18, 0, 1]);
        pkt[20..22].copy_from_slice(&5555u16.to_be_bytes());
        pkt[22..24].copy_from_slice(&9999u16.to_be_bytes());
        let udp_len = (8 + payload_len) as u16;
        pkt[24..26].copy_from_slice(&udp_len.to_be_bytes());
        pkt
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn netstack_keeps_draining_inbound_when_outbound_is_never_read() {
        let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(4);
        let (outbound_tx, _outbound_rx_never_read) = mpsc::channel::<Vec<u8>>(1);

        let stack = spawn("198.18.0.1", "fc00::1", 1400, inbound_rx, outbound_tx)
            .expect("netstack should start");

        let udp = stack.open_udp().await.expect("udp socket should open");
        let dst: SocketAddr = "1.1.1.1:53".parse().unwrap();

        for _ in 0..64 {
            let _ = udp.send_to(dst, vec![0u8; 64]).await;
        }

        tokio::time::sleep(StdDuration::from_millis(120)).await;

        for index in 0..64 {
            let send = inbound_tx.send(udp_ip_packet(32));
            tokio::time::timeout(StdDuration::from_secs(3), send)
                .await
                .unwrap_or_else(|_| {
                    panic!("netstack stopped draining inbound at packet {index}: deadlock")
                })
                .expect("inbound channel should stay open");
        }
    }

    fn checksum16(data: &[u8], initial: u32) -> u16 {
        let mut sum = initial;
        let (pairs, rest) = data.as_chunks::<2>();
        for pair in pairs {
            sum += u16::from_be_bytes(*pair) as u32;
        }
        if let Some(&last) = rest.first() {
            sum += (last as u32) << 8;
        }
        while sum >> 16 != 0 {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        !(sum as u16)
    }

    struct Segment {
        src_port: u16,
        dst_port: u16,
        seq: u32,
        flags: u8,
    }

    fn parse_tcp(pkt: &[u8]) -> Option<Segment> {
        if pkt.len() < 20 || pkt[0] >> 4 != 4 {
            return None;
        }
        let ihl = ((pkt[0] & 0x0f) as usize) * 4;
        if pkt[9] != 6 || pkt.len() < ihl + 20 {
            return None;
        }
        let tcp = &pkt[ihl..];
        Some(Segment {
            src_port: u16::from_be_bytes([tcp[0], tcp[1]]),
            dst_port: u16::from_be_bytes([tcp[2], tcp[3]]),
            seq: u32::from_be_bytes([tcp[4], tcp[5], tcp[6], tcp[7]]),
            flags: tcp[13],
        })
    }

    fn build_tcp(
        src: (Ipv4Addr, u16),
        dst: (Ipv4Addr, u16),
        seq: u32,
        ack: u32,
        flags: u8,
    ) -> Vec<u8> {
        let mut tcp = vec![0u8; 20];
        tcp[0..2].copy_from_slice(&src.1.to_be_bytes());
        tcp[2..4].copy_from_slice(&dst.1.to_be_bytes());
        tcp[4..8].copy_from_slice(&seq.to_be_bytes());
        tcp[8..12].copy_from_slice(&ack.to_be_bytes());
        tcp[12] = 5 << 4;
        tcp[13] = flags;
        tcp[14..16].copy_from_slice(&64240u16.to_be_bytes());

        let mut pseudo = Vec::new();
        pseudo.extend_from_slice(&src.0.octets());
        pseudo.extend_from_slice(&dst.0.octets());
        pseudo.push(0);
        pseudo.push(6);
        pseudo.extend_from_slice(&(tcp.len() as u16).to_be_bytes());
        pseudo.extend_from_slice(&tcp);
        let tcp_sum = checksum16(&pseudo, 0);
        tcp[16..18].copy_from_slice(&tcp_sum.to_be_bytes());

        let total = 20 + tcp.len();
        let mut ip = vec![0u8; 20];
        ip[0] = 0x45;
        ip[2..4].copy_from_slice(&(total as u16).to_be_bytes());
        ip[8] = 64;
        ip[9] = 6;
        ip[12..16].copy_from_slice(&src.0.octets());
        ip[16..20].copy_from_slice(&dst.0.octets());
        let ip_sum = checksum16(&ip, 0);
        ip[10..12].copy_from_slice(&ip_sum.to_be_bytes());

        ip.extend_from_slice(&tcp);
        ip
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_vanished_app_makes_the_netstack_tear_the_connection_down() {
        let local = Ipv4Addr::new(198, 18, 0, 1);
        let remote = Ipv4Addr::new(93, 184, 216, 34);
        let remote_port = 80u16;

        let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(64);
        let (outbound_tx, mut outbound_rx) = mpsc::channel::<Vec<u8>>(256);

        let stack = spawn("198.18.0.1", "fc00::1", 1400, inbound_rx, outbound_tx)
            .expect("netstack should start");

        let dst = SocketAddr::new(IpAddr::V4(remote), remote_port);
        let connect = {
            let stack = stack.clone();
            tokio::spawn(async move { stack.open_tcp(dst).await })
        };

        let deadline = tokio::time::Instant::now() + StdDuration::from_secs(5);

        let (client_port, client_seq) = loop {
            let pkt = tokio::time::timeout_at(deadline, outbound_rx.recv())
                .await
                .expect("the netstack should emit a syn")
                .expect("outbound channel stays open");

            if let Some(seg) = parse_tcp(&pkt) {
                if seg.dst_port == remote_port && seg.flags & 0x02 != 0 && seg.flags & 0x10 == 0 {
                    break (seg.src_port, seg.seq);
                }
            }
        };

        let syn_ack = build_tcp(
            (remote, remote_port),
            (local, client_port),
            5000,
            client_seq.wrapping_add(1),
            0x12,
        );
        inbound_tx
            .send(syn_ack)
            .await
            .expect("inbound accepts the syn-ack");

        let conn = tokio::time::timeout(StdDuration::from_secs(5), connect)
            .await
            .expect("the connect call should finish")
            .expect("the connect task should not panic")
            .expect("the connection should be established");

        drop(conn);

        let deadline = tokio::time::Instant::now() + StdDuration::from_secs(5);
        let mut saw_teardown = false;

        while let Ok(Some(pkt)) = tokio::time::timeout_at(deadline, outbound_rx.recv()).await {
            if let Some(seg) = parse_tcp(&pkt) {
                if seg.flags & 0x01 != 0 || seg.flags & 0x04 != 0 {
                    saw_teardown = true;
                    break;
                }
            }
        }

        assert!(
            saw_teardown,
            "the netstack never closed the socket after the app went away, so it leaks"
        );
    }

    fn quick_limits() -> TcpLimits {
        TcpLimits {
            connect: StdDuration::from_millis(300),
            keepalive: StdDuration::from_secs(60),
            // AETHER-APP-PATCH netstack-184-restore
            dead_peer: StdDuration::from_secs(360),
            orphan_linger: StdDuration::from_millis(300),
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_connect_nobody_answers_fails_instead_of_hanging() {
        let (_inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(64);
        let (outbound_tx, _outbound_rx) = mpsc::channel::<Vec<u8>>(256);
        let stack = spawn_with_limits(
            "198.18.0.1",
            "fc00::1",
            1400,
            inbound_rx,
            outbound_tx,
            quick_limits(),
        )
        .expect("netstack should start");

        let dst: SocketAddr = "93.184.216.34:80".parse().unwrap();
        let outcome = tokio::time::timeout(StdDuration::from_secs(5), stack.open_tcp(dst))
            .await
            .expect("a connect that is never answered must fail, not hang");

        match outcome {
            Ok(_) => panic!("nothing answered, so the connect cannot succeed"),
            Err(error) => assert!(error.to_string().contains("timed out"), "{error}"),
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_orphan_whose_far_end_never_closes_is_reset() {
        let local = Ipv4Addr::new(198, 18, 0, 1);
        let remote = Ipv4Addr::new(93, 184, 216, 34);
        let remote_port = 80u16;

        let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(64);
        let (outbound_tx, mut outbound_rx) = mpsc::channel::<Vec<u8>>(256);
        let stack = spawn_with_limits(
            "198.18.0.1",
            "fc00::1",
            1400,
            inbound_rx,
            outbound_tx,
            quick_limits(),
        )
        .expect("netstack should start");

        let dst = SocketAddr::new(IpAddr::V4(remote), remote_port);
        let connect = {
            let stack = stack.clone();
            tokio::spawn(async move { stack.open_tcp(dst).await })
        };

        let deadline = tokio::time::Instant::now() + StdDuration::from_secs(5);
        let (client_port, client_seq) = loop {
            let pkt = tokio::time::timeout_at(deadline, outbound_rx.recv())
                .await
                .expect("the netstack should emit a syn")
                .expect("outbound channel stays open");
            if let Some(seg) = parse_tcp(&pkt) {
                if seg.dst_port == remote_port && seg.flags & 0x02 != 0 && seg.flags & 0x10 == 0 {
                    break (seg.src_port, seg.seq);
                }
            }
        };

        let syn_ack = build_tcp(
            (remote, remote_port),
            (local, client_port),
            5000,
            client_seq.wrapping_add(1),
            0x12,
        );
        inbound_tx
            .send(syn_ack)
            .await
            .expect("inbound accepts the syn-ack");

        let conn = tokio::time::timeout(StdDuration::from_secs(5), connect)
            .await
            .expect("the connect call should finish")
            .expect("the connect task should not panic")
            .expect("the connection should be established");
        drop(conn);

        let fin_seq = loop {
            let pkt = tokio::time::timeout_at(deadline, outbound_rx.recv())
                .await
                .expect("the netstack should send a fin")
                .expect("outbound channel stays open");
            if let Some(seg) = parse_tcp(&pkt) {
                if seg.flags & 0x01 != 0 {
                    break seg.seq;
                }
            }
        };
        let ack = build_tcp(
            (remote, remote_port),
            (local, client_port),
            5001,
            fin_seq.wrapping_add(1),
            0x10,
        );
        inbound_tx.send(ack).await.expect("inbound accepts the ack");

        let mut saw_reset = false;
        while let Ok(Some(pkt)) = tokio::time::timeout_at(deadline, outbound_rx.recv()).await {
            if let Some(seg) = parse_tcp(&pkt) {
                if seg.flags & 0x04 != 0 {
                    saw_reset = true;
                    break;
                }
            }
        }
        assert!(
            saw_reset,
            "an orphaned connection whose far end never closes must be reset, not kept"
        );
    }

    #[tokio::test]
    async fn an_address_assigned_for_one_family_keeps_the_other() {
        let mut device = StackDevice::new(1400);
        let mut iface = Interface::new(
            Config::new(HardwareAddress::Ip),
            &mut device,
            Instant::now(),
        );
        apply_addrs(
            &mut iface,
            Some(("172.16.0.2".parse().unwrap(), 32)),
            Some(("2606:4700:110:8a36::1".parse().unwrap(), 128)),
        );
        let mut stack = NetStack {
            iface,
            device,
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 40000,
            data_in_tx: mpsc::channel(1).0,
            tcp_limits: TcpLimits::from_env(),
        };

        handle_cmd(
            &mut stack,
            Cmd::SetAddrs {
                v4: Some(("172.16.0.9".parse().unwrap(), 32)),
                v6: None,
            },
        );
        handle_cmd(
            &mut stack,
            Cmd::SetAddrs {
                v4: None,
                v6: Some(("2606:4700:110:8a36::9".parse().unwrap(), 128)),
            },
        );

        let (v4, v6) = current_addrs(&stack.iface);
        assert_eq!(v4.map(|(ip, _)| ip), Some("172.16.0.9".parse().unwrap()));
        assert_eq!(
            v6.map(|(ip, _)| ip),
            Some("2606:4700:110:8a36::9".parse().unwrap())
        );
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn flush_tx_drops_instead_of_blocking_when_outbound_is_full() {
        let (outbound_tx, outbound_rx) = mpsc::channel::<Vec<u8>>(2);
        let mut stack = NetStack {
            iface: {
                let mut device = StackDevice::new(1400);
                let config = Config::new(HardwareAddress::Ip);
                Interface::new(config, &mut device, Instant::now())
            },
            device: StackDevice::new(1400),
            sockets: SocketSet::new(Vec::new()),
            tcp_conns: HashMap::new(),
            udp_conns: HashMap::new(),
            next_id: 0,
            next_port: 40000,
            data_in_tx: mpsc::channel(1).0,
            tcp_limits: TcpLimits::from_env(),
        };

        for _ in 0..10 {
            stack.device.tx.push_back(vec![1, 2, 3]);
        }

        let dropped = flush_tx(&mut stack, &outbound_tx);

        assert!(stack.device.tx.is_empty(), "the tx queue must be drained");
        assert_eq!(
            dropped, 8,
            "everything past the channel capacity is dropped"
        );
        assert_eq!(outbound_rx.len(), 2, "the channel keeps what fits");
    }
}
