# MultiRead (Читалка)

Мультиформатный просмотрщик файлов для Android (minSdk 26, targetSdk 33).

Открывает и конвертирует в PDF для просмотра: PDF, DOC, DOCX, TXT, RTF,
XLS, XLSX, CSV, PPT, PPTX (включая PPTM/PPSX), CHM, HTML/HTM/XHTML, FRF (со спутником TIFF), JPG, PNG, TIFF/TIF (в т.ч. CCITT), BMP, SVG, DWG/DWT, DXF,
DJVU/DJV, MD, а также показывает содержимое ZIP- и RAR-архивов.

## Сборка

Требуются Termux, Android SDK (platform android-33, build-tools 34.0.0)
и `aapt2` в PATH:

```bash
bash build.sh
```

Скрипт собирает `PDFReader.apk` в корне проекта. При первом запуске
создаётся локальный `keystore.jks` (в репозиторий не попадает).

## Структура

- `app/` — исходники Android-приложения (Java, без Gradle/AndroidX)
- `jni/` — JNI-обёртки: DjVu (`djvu_jni.c`), LibreDWG (`dwg_jni.c`), libarchive (`archive_jni.c`), CHM (`chm_jni.c` + `chmlib/`)
- `jniLibs/arm64-v8a/` — готовые нативные библиотеки arm64
- `libs/` — библиотека PDFBox-Android и её ресурсы
- `build.sh` — сборка в Termux через aapt2/javac/d8/apksigner
