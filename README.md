# Sado AI — O'zbekcha AI Ovozli Yordamchi va Telefon Boshqaruv Agenti

**Sado AI** — o'zbek tilini mukammal tushunadigan, tezkor Gemini AI (Firebase AI Logic) bilan ishlaydigan, telefon funksiyalarini ovoz orqali boshqaruvchi hamda kunlik reja tuzuvchi zamonaviy Android (Jetpack Compose) ilovasi.

## Asosiy Imkoniyatlar

- **Ovozli Boshqaruv (O'zbek tilida):** Ilovalarni ochish, qo'ng'iroq qilish, SMS/xabar tayyorlash, ovoz balandligi, chiroq (flashlight), Wi-Fi, Bluetooth, ekran yorug'ligi, Bezovta qilmang (DND) va samalyot rejimi sozlamalarini ochish.
- **Reels va Lentalarni Ovoz bilan O'tkazish:** `SadoAccessibilityService` orqali Instagram Reels, TikTok va YouTube Shorts videolarini ovozli buyruq bilan keyingi/oldingi videoga o'tkazish va tizim navigatsiyasini boshqarish.
- **Ekran Tahlili va Xabar Copilot (Ekran AI):** Joriy ekran matnini o'qish yoki Android Photo Picker orqali skrinshot yuklab o'zbek tiliga tarjima qilish, kelgan xabarlarni tahlil qilib javob tavsiya berish hamda tayyor xabar yozish.
- **Kunlik Reja AI Agenti:** Kunlik maqsadlaringiz asosida vaqt bloklariga ajratilgan jadval tuzish va **Cloud Firestore** orqali hisobingizda saqlash.
- **Ekran O'chiq Paytda Tinglash va Tezkor Chaqiruv:** `SadoWakeService` (`foregroundServiceType="microphone"`) yordamida «Sado» chaqiruv so'zini tinglash, Quick Settings Tile (`SadoTileService`) va tizimning standart ovozli yordamchisi (`ACTION_ASSIST` / `ACTION_VOICE_COMMAND`) sifatida ishlash.
- **Qorong'i Rejim (Dark Mode) va Moslashuvchan UI:** Material 3 dizayn tizimi, maxsus ovoz to'lqini (Resonance Orb) animatsiyasi, qorong'i/yorug'/tizim mavzulari va planshetlar uchun moslashuvchan navigatsiya.

## Texnologiyalar

- **Til va UI:** Kotlin, Jetpack Compose (Material 3), Navigation Compose, DataStore Preferences
- **AI:** Firebase AI Logic (`gemini-3.5-flash-lite` tezkor buyruq klassifikatsiyasi va `gemini-4-hydrogen` tahlil/rejalashtirish uchun, App Check bilan)
- **Ma'lumotlar bazasi va Autentifikatsiya:** Cloud Firestore, Firebase Auth (Google Sign-In / Jetpack Credential Manager)
- **Qurilma integratsiyasi:** `AccessibilityService`, `SpeechRecognizer`, `TextToSpeech`, `ForegroundService`, `TileService`

## Loyihani Yig'ish (Build)

```bash
# Kotlin kodini tekshirish
./gradlew :app:compileDebugKotlin

# Debug APK yig'ish
./gradlew :app:assembleDebug

# Firestore xavfsizlik qoidalarini tekshirish (emulator orqali)
FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js
```

> **Eslatma (GitHub Actions orqali APK yig'ishda Google bilan kirish ishlashi uchun):**
> AI Studio GitHub'ga yuklaganda `app/google-services.json` va `app/src/main/res/values/firebase_applet_config.xml` fayllari qo'shilmay qolishi mumkin (bunday holda CI placeholder konfiguratsiya bilan yig'adi va Google Sign-In ishlamaydi).
> GitHub'dan olingan APK'da Google Sign-In, Firestore va Gemini AI to'liq ishlashi uchun GitHub repozitoriyngizda **Settings → Secrets and variables → Actions** bo'limiga quyidagi secretlarni qo'shing:
> 1. `GOOGLE_SERVICES_JSON` — `app/google-services.json` faylining to'liq matni
> 2. `FIREBASE_APPLET_CONFIG_XML` — `app/src/main/res/values/firebase_applet_config.xml` faylining to'liq matni
> 3. `DEBUG_KEYSTORE_BASE64` — agar GitHub repozitoriyning asosiy papkasida `debug.keystore.base64` fayli ko'rinmasa, ushbu fayl matnini ham secret qilib qo'shing (aks holda APK boshqa SHA-1 kaliti bilan imzolanadi)
>
> ### Agar telefonda «Account abnormality» chiqsa:
> - **OAuth Consent Screen (Google Cloud Console):** `APIs & Services → OAuth consent screen` bo'limida loyiha (`gen-lang-client-0234653597`) holati **Testing** bo'lsa, **Test users** ro'yxatiga kirayotgan Gmail manzilingizni qo'shing yoki ilovani **In production** holatiga o'tkazing.
> - **SHA-1 / SHA-256 tekshiruvi (Firebase Console):** `Project Settings → Your apps` bo'limida `com.aistudio.sadoai.vxkpmq` uchun `SHA-1` (`79:42:15:CE:03:C7:58:5D:13:A7:93:14:8C:7E:56:15:FB:24:FC:E0`) ro'yxatda borligini va GitHub Actions logidagi `Restore debug keystore` bosqichida xuddi shu `SHA1` chiqqanini tekshiring.
> - **Telefonda qayta sinash:** Eski APK'ni o'chirib yangi APK'ni o'rnating, so'ngra agar kerak bo'lsa `Sozlamalar → Ilovalar → Google Play Services → Keshni tozalash` qiling (VPN/Private DNS o'chirilgan bo'lsin).
