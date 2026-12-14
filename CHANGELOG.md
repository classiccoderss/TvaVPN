# Changelog

<!--
  The app reads this file (raw from GitHub). Per version, write the English block
  (ASCII digits) and the Persian block (Persian digits). Optional section:

    ### Files            (Persian block: ### فایل‌ها)
    - path/of/changed/file

  About > Changelog in the app shows ONLY these paths; the update page shows the
  rest of each block as release notes.
-->

## 1.8.4 - 2026-12-13

### New
- **Pick the exit country in the tvaVPN mode** (Settings > Connection). The engine can
  leave Cloudflare through a public NAT64, and Cloudflare then puts the exit in that
  country. The four countries with a public NAT64 are offered: the Netherlands, the
  United Kingdom, Finland and the United States. Choosing one runs the tunnel as gool and
  passes `--nat64`; "Automatic" keeps the nearest exit.
- **Engine core 2.5.0.** The tunnel engine is the new upstream release. It carries the faster
  scan (working WARP gateways first), HTTP/2 reconnects on a 400, a faster mim start, Psiphon
  through a password-protected local proxy, Tor and Psiphon working on newer Android, and fixes
  for UDP with `--bind 0.0.0.0` and `--route-block`/`--route-direct` on the Tor and Psiphon ports.
- **HTTP/3 handshake opener** (Settings > Engine): automatic, a STUN request, a QUIC v2 packet, or
  nothing. Iran cuts an unrecognised UDP flow after a dozen packets; a STUN start looks like a call.
- **Handshake helper**: make the first handshake through a helper abroad (a region such as `DE`
  starts Psiphon there, or give your own proxy), then move the connection to your own line.
- **MASQUE server names**: choose the names the MASQUE handshakes send, one name or a list.
- **gool exit through NAT64**: automatic (NL, GB, FI, US), off, a country, or your own /96 prefix.
- **Every engine brought up to date.** hev-socks5-tunnel 2.21.0 (UDP session timeouts, less
  memory on 16 KB pages, stop no longer hangs), lyrebird 0.10.1 for Tor bridges, Psiphon from
  the newest fork commit, and Hysteria 2.14.0. Tor itself and the Aether engine stay on core
  2.5.0, which is the current release; Xray stays on the pinned v25.12.8 on purpose (newer
  cores refuse `allowInsecure` and the mKCP `seed` that real share links still carry).

### Ported from Aether 1.7.0 and 1.8.0
- **A refused VPN consent is now visible.** When the system closes the consent without a dialog
  (another app is the Always-on VPN, a work profile blocks VPN changes, a screen overlay blocks OK),
  the home screen shows an error and a dialog that says why and opens the VPN settings. Before, the
  connect button looked dead.
- **The engine is asked when it is ready, not when its port opens.** The engine binds its SOCKS5
  listener before a tunnel exists, so "port open" was true long before it could serve. The app now
  reads the engine's own serving line and its terminal error, so a slow MASQUE start is no longer
  killed by a fixed 4-second handshake, and a dead engine still fails at once.
- **A damaged identity file heals itself.** Every vault read and write is serialised, only UTF-8 TOML
  is sealed or restored, and damaged copies are removed so the engine provisions a fresh identity.
  The engine itself now moves a non-UTF-8 identity aside instead of dying on every start.
- **The VPN interface is retried, with the real reason.** On some ROMs `establish()` fails right after
  the previous interface closes; it is now tried three times, and a failure reports what the system
  said instead of a generic message (#134).
- **The kill switch says why nothing works.** It names the mode (normal or strict) and what the
  buttons do now (#131).
- **Split tunnel: system apps and the Captive Portal.** The app picker has a "Show system apps"
  switch and pins the Captive Portal sign-in app first, with a tip for hotel and airport Wi-Fi
  (#117). System and network components carry a tag that says what they are.
- **MASQUE server names (SNI), with chatgpt.com first.** A list of names the MASQUE handshake can
  carry. Before connecting, each name is tested on your network; a blocked name moves to the end, a
  failed attempt tries the next name, and the name that carried real traffic is remembered for that
  network. "Add suggested names" adds the full built-in list (chatgpt.com, chat.openai.com,
  speedtest.net, github.com and more); "Restore defaults" puts back the first five.
- **TLS and API options from the desktop build.** Server names, certificate checks, TLS 1.3 ciphers,
  key shares, signature algorithms, certificate compression, ALPS, trust anchors, padding, GREASE and
  the WARP API address. Every empty field means the engine default.
- **Lantern and Lantern → Psiphon.** Two new modes in Settings > Connection. Lantern's own
  open-source core (`liblantern.so`) finds its free servers by itself, so nothing has to be entered.
  The second mode dials Psiphon through Lantern.

---

## ۱٫۸٫۴ - ۱۴۰۵/۰۹/۲۲

### تازه
- **انتخاب کشور خروجی در حالت tvaVPN** (تنظیمات > اتصال). موتور می‌تواند از یک ⁨NAT64⁩ عمومی
  از کلادفلر بیرون بیاید، و کلادفلر خروجی را در همان کشور می‌گذارد. چهار کشوری که ⁨NAT64⁩
  عمومی دارند پیشنهاد می‌شوند: هلند، بریتانیا، فنلاند و آمریکا. انتخاب هر کدام تونل را با
  ⁨gool⁩ اجرا می‌کند و ⁨`--nat64`⁩ را می‌فرستد؛ «خودکار» نزدیک‌ترین خروجی را نگه می‌دارد.
- **هستهٔ ۲٫۵٫۰.** موتور تونل نسخهٔ تازهٔ بالادست است: اسکن سریع‌تر (گیت‌وی‌هایی که واقعاً ⁨WARP⁩
  می‌دهند اول امتحان می‌شوند)، اتصال دوبارهٔ ⁨HTTP/2⁩ روی پاسخ ⁨400⁩، شروع سریع‌تر ⁨mim⁩، ⁨Psiphon⁩
  از طریق پروکسی محلی دارای رمز، کار کردن ⁨Tor⁩ و ⁨Psiphon⁩ روی اندرویدهای تازه‌تر، و رفع اشکال
  ⁨UDP⁩ با ⁨`--bind 0.0.0.0`⁩ و ⁨`--route-block`/`--route-direct`⁩ روی پورت‌های ⁨Tor⁩ و ⁨Psiphon⁩.
- **آغازگر دست‌دهی ⁨HTTP/3⁩** (تنظیمات > موتور): خودکار، درخواست ⁨STUN⁩، بستهٔ ⁨QUIC v2⁩ یا هیچ‌چیز.
  شبکه‌های ایران یک جریان ⁨UDP⁩ ناشناس را بعد از چند بسته قطع می‌کنند؛ شروع با ⁨STUN⁩ مثل یک تماس است.
- **کمک‌کنندهٔ دست‌دهی**: دست‌دهی اول را از یک کمک‌کنندهٔ خارجی انجام بده (کد دوحرفی مثل ⁨`DE`⁩
  همان‌جا ⁨Psiphon⁩ را بالا می‌آورد، یا پروکسی خودت را بده)، بعد اتصال با سرعت کامل به خط خودت منتقل شود.
- **نام‌های سرور ⁨MASQUE⁩**: نام‌هایی که دست‌دهی‌های ⁨MASQUE⁩ می‌فرستند را انتخاب کن، یک نام یا چند نام.
- **خروج ⁨gool⁩ از ⁨NAT64⁩**: خودکار (هلند، بریتانیا، فنلاند، آمریکا)، خاموش، یک کشور، یا پیشوند ⁨/96⁩ خودت.
- **همهٔ موتورها به‌روز شدند.** ⁨hev-socks5-tunnel 2.21.0⁩ (مهلت نشست ⁨UDP⁩، حافظهٔ کمتر روی
  صفحه‌های ۱۶ کیلوبایتی، توقف دیگر گیر نمی‌کند)، ⁨lyrebird 0.10.1⁩ برای پل‌های ⁨Tor⁩، ⁨Psiphon⁩ از
  تازه‌ترین کامیت فورک، و ⁨Hysteria 2.14.0⁩. خود ⁨Tor⁩ و موتور ⁨Aether⁩ روی هستهٔ ۲٫۵٫۰ می‌مانند
  که نسخهٔ کنونی است؛   ⁨Xray⁩ عمداً روی ⁨v25.12.8⁩ می‌ماند (هسته‌های تازه‌تر ⁨`allowInsecure`⁩ و
  ⁨`seed`⁩ را که لینک‌های واقعی هنوز دارند قبول نمی‌کنند).

### آورده‌شده از Aether 1.7.0 و 1.8.0
- **رد شدن اجازهٔ VPN حالا دیده می‌شود.** وقتی سیستم کادر اجازه را بدون نمایش می‌بندد (برنامهٔ دیگری
  «VPN همیشه روشن» است، پروفایل کاری تغییر VPN را منع می‌کند، یا لایهٔ روی صفحه دکمهٔ تأیید را
  می‌بندد)، صفحهٔ اصلی خطا و کادری نشان می‌دهد که دلیل را می‌گوید و تنظیمات VPN را باز می‌کند.
  قبلاً دکمهٔ اتصال بی‌واکنش به نظر می‌رسید.
- **از خود موتور پرسیده می‌شود که آماده است یا نه، نه از باز شدن پورتش.** موتور شنوندهٔ ⁨SOCKS5⁩ را
  قبل از بالا آمدن تونل باز می‌کند، پس «پورت باز است» خیلی زود درست می‌شد. برنامه حالا خط
  «سرو می‌کند» و خطای پایانی موتور را می‌خواند؛ بنابراین شروع کند ⁨MASQUE⁩ دیگر با دست‌دادن
  چهارثانیه‌ای ثابت کشته نمی‌شود و موتور مرده همان لحظه شکست می‌خورد.
- **فایل هویت خراب خودش را درمان می‌کند.** هر خواندن و نوشتن گاوصندوق سریالی شد، فقط ⁨TOML⁩ معتبر
  ⁨UTF-8⁩ مهر و بازگردانی می‌شود، و نسخهٔ خراب پاک می‌شود تا موتور هویت تازه بسازد. خود موتور هم
  هویت غیر ⁨UTF-8⁩ را کنار می‌گذارد به‌جای اینکه در هر شروع بمیرد.
- **رابط VPN دوباره تلاش می‌شود، با دلیل واقعی.** در بعضی رام‌ها ⁨`establish()`⁩ درست بعد از بسته
  شدن رابط قبلی شکست می‌خورد؛ حالا سه بار تلاش می‌شود و خطا می‌گوید سیستم چه گفت، نه یک پیام
  کلی (#134).
- **کش‌سوئیچ می‌گوید چرا هیچ‌چیز کار نمی‌کند.** حالت (عادی یا سخت) و کار دکمه‌ها را می‌گوید (#131).
- **تونل تقسیمی: برنامه‌های سیستمی و Captive Portal.** انتخاب‌گر برنامه کلید «نمایش برنامه‌های
  سیستمی» دارد و برنامهٔ ورود Captive Portal را با راهنمای وای‌فای هتل و فرودگاه در ابتدا می‌گذارد
  (#117). برنامه‌های سیستمی و شبکه برچسبی دارند که نوعشان را می‌گوید.
- **نام سرور MASQUE (SNI)، با chatgpt.com در ابتدا.** فهرستی از نام‌هایی که دست‌دهی MASQUE
  می‌تواند بفرستد. قبل از اتصال هر نام روی شبکهٔ شما آزمایش می‌شود؛ نام مسدود به آخر می‌رود،
  تلاش ناموفق نام بعدی را امتحان می‌کند، و نامی که دادهٔ واقعی برد، برای همان شبکه یاد می‌ماند.
  «افزودن نام‌های پیشنهادی» کل فهرست داخلی را اضافه می‌کند (chatgpt.com، chat.openai.com،
  speedtest.net، github.com و بیشتر)؛ «بازگردانی پیش‌فرض‌ها» پنج نام اول را برمی‌گرداند.
- **گزینه‌های TLS و API نسخهٔ دسکتاپ.** نام سرورها، بررسی گواهی، رمزهای TLS 1.3،
  key share، الگوریتم امضا، فشرده‌سازی گواهی، ALPS، trust anchor، padding، GREASE و آدرس API
  یکپارچه. هر فیلد خالی یعنی مقدار پیش‌فرض موتور.
- **Lantern و Lantern → Psiphon.** دو حالت تازه در تنظیمات > اتصال. هستهٔ متن‌باز خود لنترن
  (⁨`liblantern.so`⁩) سرورهای رایگانش را خودش پیدا می‌کند، پس چیزی نباید وارد شود. حالت دوم
  سایفون را از داخل لنترن وصل می‌کند.

---

## 1.8.4 - 2026-11-26

### Fixed
- **The app and the notification no longer disagree about the tunnel.** The connection state lived
  only in the screen's process, so after a Recents swipe on MIUI/HyperOS the app could open on a
  fresh "disconnected" while the VPN was still up (and the shade still said connected). Opening the
  app now asks the service which side is right: a live session is republished as Connected, and if
  the session really is gone while "stay connected" is on, it is restored right away instead of
  leaving a stale "connected" notification behind.
- **A system start no longer leaves the notification on "starting the core".** Android's own
  `android.net.VpnService` start request re-posted the foreground notification with the launch text
  and then returned without a connect, so that text stayed on screen over a working tunnel. It now
  keeps the notification it finds and repaints the real state.

---

## ۱٫۸٫۴ - ۱۴۰۵/۰۹/۰۵

### درست شد
- **برنامه و نوتیفیکیشن دیگر دربارهٔ اتصال با هم تناقض ندارند.** وضعیت اتصال فقط در حافظهٔ صفحه بود؛
  بعد از بستن از «برنامه‌های اخیر» در MIUI/HyperOS ممکن بود برنامه با حالت «وصل نیست» باز شود در
  حالی که VPN هنوز بالا بود (و نوتیفیکیشن هنوز «متصل» می‌نوشت). حالا باز کردن برنامه از سرویس
  می‌پرسد کدام درست است: اگر اتصال زنده باشد «متصل» منتشر می‌شود، و اگر واقعاً قطع شده باشد و
  گزینهٔ «متصل بمان» روشن باشد همان‌جا دوباره وصل می‌شود؛ نوتیفیکیشن کهنه باقی نمی‌ماند.
- **اجرای سرویس توسط سیستم دیگر نوتیفیکیشن را روی «در حال راه‌اندازی هسته…» جا نمی‌گذارد.** درخواست
  خود اندروید (`android.net.VpnService`) نوتیفیکیشن را با متن شروع دوباره می‌نوشت و بعد بدون اتصال
  برمی‌گشت، پس آن متن روی یک تونل سالم می‌ماند. حالا نوتیفیکیشن موجود نگه داشته و وضعیت واقعی
  دوباره نوشته می‌شود.

---

## 1.8.3 - 2026-11-26

### Fixed
- **The tunnel no longer restarts by itself.** Android re-opens a running VPN by starting the
  service with its own `android.net.VpnService` intent. That intent carried no settings, and the
  service treated it as a new connect: it tore down the healthy session and dialled again from
  scratch (with default settings). It is now handled as what it is - a restore request - so
  swiping the app out of Recents or opening it again keeps the same connection.
- **The Xiaomi Autostart row goes away once Autostart is on.** The app now reads MIUI/HyperOS'
  Autostart state where the ROM allows it, and also treats a successful background restart of the
  VPN service as proof that the permission works, so the Settings step is no longer shown for
  something already done.

---

## ۱٫۸٫۳ - ۱۴۰۵/۰۹/۰۵

### درست شد
- **تونل دیگر خودش از اول وصل نمی‌شود.** اندروید برای بازگرداندن یک VPN فعال، سرویس را با intent
  خودش (`android.net.VpnService`) اجرا می‌کند. آن intent تنظیمات همراه نداشت و برنامه آن را
  «اتصال تازه» حساب می‌کرد: اتصال سالم را قطع و از نو (با تنظیمات پیش‌فرض) وصل می‌کرد. حالا
  به‌عنوان درخواست بازگردانی شناخته می‌شود؛ پس بستن برنامه از «برنامه‌های اخیر» یا باز کردن دوبارهٔ
  آن، همان اتصال را نگه می‌دارد.
- **ردیف «اجرای خودکار» شیائومی وقتی روشن باشد نشان داده نمی‌شود.** برنامه وضعیت اجرای خودکار
  MIUI/HyperOS را هر جا ROM اجازه بدهد می‌خواند و شروع موفق سرویس در پس‌زمینه را هم مدرک
  روشن‌بودن این اجازه می‌گیرد، بنابراین این مرحله دیگر برای کاری که انجام شده نشان داده نمی‌شود.

---

## 1.7.1 - 2026-10-30

### Changed
- **Connection:** changes to how the app connects.
- **App speed:** the app is faster.

### Added
- **Update notification.** The app now notifies you when a new version is available.

---

## ۱٫۷٫۱ - ۱۴۰۵/۰۸/۰۸

### تغییر کرد
- **اتصال:** تغییراتی در نحوهٔ اتصال برنامه.
- **سرعت برنامه:** سرعت برنامه بهتر شد.

### اضافه شد
- **اطلاع‌رسانی بروزرسانی.** وقتی نسخهٔ جدید منتشر شود، برنامه به شما اطلاع می‌دهد.

---

## 1.6.0 - 2026-10-29

### Changed
- **Connection screen rewritten.** The single glass card with the travelling light is gone.
  Under the power button there is now plain status text with the session timer, and one
  flat panel with speeds, address, route and latency.
- Engine core is 2.4.0.

### Added
- **Hysteria 2 in custom configs.** `hysteria2://` and `hy2://` links (auth, SNI, ALPN,
  `insecure`, Salamander obfuscation, certificate pinning, port hopping) and Xray JSON
  outbounds with `protocol: hysteria` can be imported and run. Hysteria 1 links get a
  clear "not supported" message. The config runs through Hysteria's own official client
  binary (`libhysteria.so`), not through Xray: current Xray releases have dropped the
  `allowInsecure` option that most shared Hysteria2 links depend on, so running it there
  could never actually reach those servers. Tested end-to-end against a real Hysteria 2
  server (salamander obfuscation, SNI, the insecure-certificate flag, port hopping). The
  original Xray core is untouched and still runs every other protocol exactly as before.

### Removed
- The "Ready to edit" chip on the Settings summary. Only "Locked while connected" is shown now.

---

## ۱٫۶٫۰ - ۱۴۰۵/۰۸/۰۷

### تغییر کرد
- **صفحهٔ اتصال از نو نوشته شد.** کارت شیشه‌ای و نور متحرک حذف شد. زیر دکمهٔ روشن/خاموش
  حالا متن وضعیت ساده با زمان‌سنج نشست است، و یک پنل تخت با سرعت، آدرس، مسیر و تأخیر.
- هستهٔ موتور ۲٫۴٫۰ شد.

### اضافه شد
- **پشتیبانی ⁨Hysteria 2⁩ در کانفیگ‌های دلخواه.** لینک‌های ⁨hysteria2://⁩ و ⁨hy2://⁩ (با
  ⁨auth⁩، ⁨SNI⁩، ⁨ALPN⁩، گزینهٔ نادیده‌گرفتن گواهی، مبهم‌سازی سالاماندر، قفل گواهی و پرش
  پورت) و خروجی‌های JSON ⁨Xray⁩ با ⁨protocol: hysteria⁩ وارد و اجرا می‌شوند. لینک‌های
  ⁨Hysteria 1⁩ با پیام روشن «پشتیبانی نمی‌شود» رد می‌شوند. این کانفیگ با کلاینت رسمی خود
  ⁨Hysteria⁩ (فایل ⁨libhysteria.so⁩) اجرا می‌شود، نه با ⁨Xray⁩: نسخه‌های فعلی ⁨Xray⁩ گزینهٔ
  ⁨allowInsecure⁩ را که بیشتر لینک‌های اشتراکی ⁨Hysteria2⁩ به آن نیاز دارند حذف کرده‌اند،
  پس اجرا از آن مسیر هرگز نمی‌توانست واقعاً به آن سرورها وصل شود. روی یک سرور ⁨Hysteria 2⁩
  واقعی آزمایش شد. هستهٔ اصلی ⁨Xray⁩ دست‌نخورده مانده و دقیقاً مثل قبل بقیهٔ پروتکل‌ها را
  اجرا می‌کند.

### حذف شد
- تگ «آمادهٔ ویرایش» در خلاصهٔ تنظیمات. فقط «قفل هنگام اتصال» نشان داده می‌شود.

---

## 3.0 - 2026-10-24

### Added
- **Export & import settings** (Settings > App). Saves the tunnel settings to a small
  JSON file with the system file picker and restores them, with a confirmation
  dialog. Passwords, tokens, the Zero Trust sign-in and the upstream proxy are never
  written to the file and are never changed by an import.
- **Telegram channel button** in About: opens the channel straight in the Telegram app
  (falls back to the web page when Telegram is not installed).
- **Signature lock.** The app only runs when it is signed with the official release key.
  A copy signed with any other key shows an error screen (with its own certificate
  fingerprint) and never connects. Debug builds are exempt.

### Changed
- Every option picker is now a **drop-down list**: the tab-like option cards and the
  bottom-sheet pickers are gone.
- The app is now **tvaVPN**, with a new app icon, notification icon, TV banner and
  in-app mark.
- About shows this edition's own GitHub link and Telegram channel.
- Version is 3.0 (versionCode 30).

### Removed
- The AI assistant (chat, advisor, explanation hints and the Gemini key field).
- The "What's new" dialog and the announcements archive.

### Fixed
- The IP on the connection card always matches the state. It is cleared the moment the VPN
  disconnects (also when disconnecting from the notification, the tile or the widget), a late
  self-test can no longer put the old tunnel IP back, and while connecting the card says
  "checking" instead of "unavailable".
- When the system destroys the VPN service (for example after swiping the app out of the
  recent-apps list on some phones) and restarts it, the tunnel now reconnects with the saved
  settings instead of staying off. A tunnel the user switched off never comes back by itself.

### Accessibility
- Drop-down fields are announced as drop-down lists, and every item as a radio button
  that says whether it is selected.
- The export/import buttons are announced as buttons, the disabled import button as
  disabled, and the result of an export or import is spoken as well as shown.

---

## ۳٫۰ - ۱۴۰۵/۰۸/۰۲

### اضافه شد
- **خروجی و ورودی تنظیمات** (تنظیمات > برنامه): تنظیمات تونل را در یک فایل JSON ذخیره
  و دوباره وارد می‌کند، با کادر تأیید. رمز، توکن، ورود Zero Trust و پروکسی بالادستی
  هرگز در فایل نمی‌آیند و ورودی هم آن‌ها را تغییر نمی‌دهد.
- **دکمهٔ کانال تلگرام** در «درباره»: کانال را مستقیم در برنامهٔ تلگرام باز می‌کند.
- **قفل امضا:** برنامه فقط با کلید رسمی امضا اجرا می‌شود. نسخهٔ امضاشده با کلید دیگر
  صفحهٔ خطا نشان می‌دهد و هرگز وصل نمی‌شود (نسخهٔ debug مستثناست).

### تغییر کرد
- همهٔ انتخاب‌گرها **لیست کشویی** شدند؛ کارت‌های برگه‌مانند و پنجره‌های پایین‌صفحه حذف شدند.
- نام برنامه **tvaVPN** شد، با آیکون، آیکون اعلان، بنر تلویزیون و نشان جدید.
- بخش «درباره» لینک گیت‌هاب و کانال تلگرام همین نسخه را نشان می‌دهد.
- نسخه ۳٫۰ (versionCode 30).

### حذف شد
- دستیار هوش مصنوعی (گفتگو، مشاور، راهنماهای توضیحی و کلید Gemini).
- پنجرهٔ «تغییرات نسخه» و آرشیو اطلاعیه‌ها.

### رفع اشکال
- IP روی کارت اتصال همیشه با وضعیت می‌خواند: لحظهٔ قطع شدن VPN پاک می‌شود (حتی اگر از اعلان، تایل
  یا ویجت قطع کنید)، نتیجهٔ دیرهنگام خودآزمایی دیگر IP قدیمی را برنمی‌گرداند، و هنگام اتصال به‌جای
  «در دسترس نیست» نوشته می‌شود «در حال بررسی».
- وقتی سیستم سرویس VPN را از بین ببرد و دوباره راه بیندازد (مثلاً بعد از بستن برنامه از فهرست
  برنامه‌های اخیر در بعضی گوشی‌ها)، تونل با تنظیمات ذخیره‌شده دوباره وصل می‌شود. تونلی که کاربر خودش
  قطع کرده باشد هرگز خودبه‌خود برنمی‌گردد.

### دسترس‌پذیری
- فیلدهای کشویی «لیست کشویی» و هر گزینه «دکمهٔ رادیویی» با وضعیت انتخاب خوانده می‌شود.
- دکمه‌های خروجی/ورودی «دکمه» و دکمهٔ غیرفعال «غیرفعال» خوانده می‌شود و نتیجهٔ عملیات
  هم نوشته و هم گفته می‌شود.
