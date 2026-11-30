# Changelog — Sol (سول)

## [3.2.0] — برنامهٔ مستقل
- شناسهٔ جدید `ir.sol.assistant`: کنار نسخه‌های قدیمی Sol نصب می‌شود و ربطی به آن‌ها ندارد.
- کلید امضای ثابت (`debug.keystore.base64`): به‌روزرسانی‌های بعدی بدون حذف برنامه نصب می‌شوند.
- دکمهٔ «دانلود همهٔ مدل‌های پیشنهادی» در تنظیمات؛ ابزار پاک‌سازی نسخهٔ قدیمی حذف شد.

## [3.1.0] — جست‌وجوی خرید، دیوار و زیرنویس فارسی ویدئو
### اضافه شد
- **جست‌وجوی کالا با صدا** در ترب و دیجی‌کالا: ارزان‌ترین، باکیفیت‌ترین (امتیاز با در نظر گرفتن تعداد نظر)، بیشترین رضایت، و سقف قیمت. لوازم جانبی و قیمت‌های پرت حذف می‌شوند. نتایج به‌صورت کارت قابل لمس نمایش داده و سه نتیجهٔ اول با صدا خوانده می‌شوند.
- **جست‌وجو در دیوار** با شهر (در فرمان یا پیش‌فرض تنظیمات) و علامت‌گذاری آگهی‌های زیر قیمت بازار و قیمت‌های مشکوک.
- **زیرنویس فارسی ویدئو**: اشتراک‌گذاری از گالری یا انتخاب در صفحهٔ «ویدئو». گفتار انگلیسی روی گوشی با Moonshine v2 به متن تبدیل می‌شود، متن آنلاین ترجمه و با Media3 Transformer روی ویدئو چسبانده می‌شود (فونت وزیرمتن، حاشیهٔ سیاه). کار در سرویس پیش‌زمینه با اعلان پیشرفت و دکمهٔ لغو ادامه می‌یابد.
- ۵ تست واحد جدید (۱۴ تست در کل).

## [3.0.0] — بازنویسی سبک
### تغییر کرد
- تشخیص گفتار: Vosk small-fa → **sherpa-onnx + Shenava (FastConformer CTC)** با **Silero VAD** (پایان جمله با سکوت واقعی).
- هوش مصنوعی: LiteRT-LM با GPU (در Galaxy A12 گیر می‌کرد) → **فقط CPU** با timeout بارگذاری/پاسخ و تخلیهٔ خودکار؛ مدل پیش‌فرض Qwen3-0.6B INT4.
- صدا: TTS سیستم + Piper دست‌ساز روی onnxruntime → **Piper از طریق همان sherpa-onnx** (یک کتابخانهٔ بومی برای گفتار و شنیدار).
- رابط کاربری: Jetpack Compose → View ساده؛ Room/DataStore/WorkManager → SharedPreferences و AlarmManager.
- NLU: طبقه‌بند آماری + ۲۹ مهارت → تجزیه‌گر قاعده‌محور کوچک با فرمان‌های مشخص.
- کد: حدود ۳۳٬۰۰۰ خط → حدود ۲٬۱۰۰ خط Kotlin.
### حذف شد
- تأیید هویت صوتی مالک (همهٔ فرمان‌ها را مسدود می‌کرد)، کلمهٔ بیداری، سرویس پیش‌زمینه، ویجت، کاشی تنظیمات سریع، حافظه/نقش‌ها، کتاب‌ها و RAG، جست‌وجوی وب، پشتیبان رمزنگاری‌شده، Detekt/JaCoCo.

---


## [2.0.0] — Milestone M8: Tests, CI, Reliability & Repo Hygiene
### Added
- **Comprehensive M8 Verification Suite:**
  - Table-driven `PersianTextNormalizer` & `PersianNumbers` coverage.
  - Exhaustive `JalaliCalendar` leap year, Esfand 29/30 boundaries, month length, and 200-year daily bijection round-trip tests + command latency benchmark (`p50`/`p95`).
  - Strict `DialogueManager` & `TaskManager` invariants verifying calls/SMS never launch without explicit confirmation, plus success/failure/permission-missing coverage across all 29 registered skills and 7 `WorkManager` workers.
  - Room `v6 -> v7` FTS4 rebuild migration test, release non-destructive DB guard test, multi-MB `SOL_BACKUP_V3` round-trip/tamper/truncation/rollback tests, and local `HttpServer` download resume/SSRF/MIME/`TODO(verify)` tests.
  - Robolectric Jetpack Compose UI tests for `CommunicationConfirmationDialog`, `ReliabilityScreen`, and `ChatBubbleCard` clarification actions.
- **Settings Reliability Screen (One UI Core / Android 12+):** Battery optimization status & deep link (no extra permissions), exact-alarm status, notification status, Persian Samsung "Never sleeping apps" instructions, last-reminder diagnostic, 1-minute self-test, RAM/disk status, and recommended SLM model display.
- **CI & Tooling:** Committed Gradle 9.3.1 Wrapper (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`), Detekt + Android Lint + JaCoCo (`0.8.13`) + NLU evaluation gate in `.github/workflows/build-android-apk.yml`, action pinning to commit SHAs, deterministic debug keystore restoration (`DEBUG_KEYSTORE_BASE64`), dynamic `versionName` APK packaging with `SHA256SUMS`, and `.github/dependabot.yml`.
- **Documentation & Hygiene:** Added bilingual `README.md`, `PRIVACY.md`, `SECURITY.md`, `ARCHITECTURE.md`, `CONTRIBUTING.md`, `CHANGELOG.md`, and owner `LICENSE` placeholder; removed obsolete `public/assets/aistudio/` artifacts and fixed `metadata.json` / `.env.example`.

## Prior Milestones (M1–M7 & N1–N5)
- **M7 (Knowledge, RAG, SLM & Download Resilience):** Streaming Room FTS4 + BM25 `BookRagEngine`, optional lazy `LocalSlmEngine` (`LiteRT-LM`) with `<DATA>` prompt isolation, `SolHttpClient` SSRF/HTTPS/SHA-256 `DownloadWorker`, `SOL_BACKUP_V3` streaming AES-256-GCM backups, and `SolMemoryOptimizer`.
- **M6 (Voice Pipeline & Accessibility):** `VoskVoiceEngine` offline ASR, audio focus & AEC/NS handling, end-pointing & wake-word timeout controls, and `TtsManager` system TTS routing.
- **N1–N5 (User-Approved Offline Extensions):**
  - **N1:** User-confirmed web search via `Jsoup` (`WebSearchSkill`, no API keys).
  - **N2:** Screen-off `MicForegroundService` (`FOREGROUND_SERVICE_MICROPHONE`).
  - **N3:** Self-contained Persian Piper ONNX TTS engine (`onnxruntime-android` `arm64-v8a`, `PersianPhonemizer`, `PiperConfig` SHA-256 check).
  - **N4:** Continuous post-wake listening mode and audio cue controls.
  - **N5:** Optional local owner speaker verification (`SpeakerEmbedder`, `SpeakerVerifier`, `OwnerProfile` via `EncryptedFile`, `InactiveFailSafe` when unconfigured).
- **M5 (Offline Skills & Quick Surfaces):** Offline timer & stopwatch, permissionless flashlight toggle, Jalali-to-Gregorian calendar event insert, `SafeCalculator`, notes/to-do lists, media/settings/app controls, Quick Settings tile, and home-screen widget.
- **M4 (Hybrid NLU, Dialogue & Online Learning):** `StatisticalIntentClassifier` (TF-IDF + Multinomial LR), `HybridNluEngine`, multi-turn `DialogueManager` with slot filling, clarification choices, and `user_utterance_examples` adaptation.
- **M3 (Persian Normalization & Evaluation Harness):** `PersianTextNormalizer`, `ColloquialLexicon`, and golden evaluation suite.
- **M1–M2 (Reliability, Security & Persistence Foundation):** Room v1–v6 migrations, `ExactAlarmScheduler` + `BootReceiver`, `WorkManager` workers, `ConfirmationManager` communication gates, and honest privacy/capability auditing.
