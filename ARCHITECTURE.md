# معماری Sol v3

اصل طراحی: **کمترین لایه، کمترین وابستگی، موتورها فقط وقتی لازم‌اند در RAM.**

```
MainActivity (View ساده، بدون Compose)
      │  StateFlow
      ▼
Assistant ──► Nlu (قاعده‌محور) ──► Command
   │                                 │
   ├─ SpeechInput (AudioRecord + Silero VAD)      ├─ Phone: Intentهای سیستم (ساعت، تماس، پیامک)
   ├─ Asr  (sherpa-onnx, Shenava CTC)             ├─ Reminders: AlarmManager + اعلان
   ├─ Tts  (sherpa-onnx, Piper VITS)              └─ Llm: LiteRT-LM روی CPU
   └─ ModelStore (دانلود/ورود/فهرست مدل‌ها)
```

| فایل | وظیفه |
|---|---|
| `SolApp.kt` | DI دستی (`Graph`)، آزادسازی موتورها در `onTrimMemory` |
| `core/PersianText.kt` | یکسان‌سازی متن فارسی، تبدیل عدد گفتاری به رقم |
| `core/Jalali.kt` | تاریخ شمسی |
| `core/Nlu.kt` | تبدیل جمله به `Command` + ماشین‌حساب |
| `core/Assistant.kt` | حلقهٔ اصلی: شنیدن → فهمیدن → انجام → گفتن |
| `core/Phone.kt` | Intentهای سیستم، مخاطبین، یادآورها، BootReceiver |
| `core/Prefs.kt` | تنظیمات (SharedPreferences) |
| `voice/Voice.kt` | ضبط + VAD، ASR، TTS، آماده‌سازی متن برای خواندن |
| `llm/Llm.kt` | مدل زبانی: بارگذاری با timeout، پاسخ جریانی، تخلیهٔ خودکار پس از ۳ دقیقه |
| `models/ModelStore.kt` | فهرست مدل‌ها، دانلود ادامه‌دار، استخراج tar.bz2 |
| `ui/MainActivity.kt` | صفحهٔ گفت‌وگو و تنظیمات |

## تصمیم‌های کلیدی
- **LLM فقط CPU**: GPU گوشی (PowerVR GE8320) با LiteRT کار نمی‌کند؛ v2 همین‌جا گیر می‌کرد. بارگذاری و پاسخ هر دو timeout دارند.
- **پایان جمله با VAD**: ضبط تا ۰٫۸ ثانیه سکوت واقعی ادامه می‌یابد و کل جمله یکجا به مدل CTC داده می‌شود (نه قطع شدن در اولین مکث).
- **کار سیستم را تکرار نکن**: تایمر/زنگ/تماس/پیامک به برنامه‌های خود گوشی سپرده می‌شود.
- **بدون Compose/Room/WorkManager/Hilt**: شروع سریع‌تر و APK کوچک‌تر روی Cortex-A53.
- **امنیت تماس**: تماس فقط پس از «بله»؛ پیامک را خود کاربر ارسال می‌کند.
