# GPP FRC Video

**GPP FRC Video** — Android‑приложение, которое берёт готовый видеофайл и делает картинку
более плавной, генерируя промежуточные кадры (frame‑rate up‑conversion, 2x / 3x / 4x).

Алгоритм генерации кадров — это **тот же adaptive temporal blend**, что и в Zygisk/Magisk‑модуле
[`gpp_frc_repo`](https://github.com/). В отличие от модуля, который перехватывает рендер игры
в реальном времени и требует root, это приложение работает **офлайн с обычным видеофайлом** и
никакого root не требует.

## Как это работает

1. Выбираете видео из галереи.
2. Приложение декодирует его через `MediaCodec` прямо в текстуру OpenGL ES.
3. Между каждой парой соседних настоящих кадров GPU‑шейдер синтезирует один или несколько
   промежуточных кадров (adaptive blend).
4. Настоящие и сгенерированные кадры кодируются обратно в `MediaCodec` энкодер и собираются
   в новый MP4 с удвоенной (утроенной / учетверённой) частотой кадров.
5. Звук из исходного файла копируется без изменений.
6. Результат сохраняется в галерею в папку **Movies/GPP FRC Video**.

Вся обработка идёт **на GPU без чтения пикселей на CPU** — так же, как в исходном проекте.

## Алгоритм генерации кадра (adaptive temporal blend)

Это не простой `mix(prev, cur)`. Портирован один-в-один из `jni/frame_gen.cpp` (GLES)
и синхронного с ним `jni/blend.comp` (Vulkan compute). Используются дешёвые сигналы,
работающие только по двум финальным кадрам:

- **reactive mask** — нестабильные пиксели больше доверяют текущему кадру, чем истории;
- **composition mask** — сглаживание пространственно связное, а не «крапинками»;
- **instability / reset mask** — экстремальные изменения мягко сбрасываются к текущему кадру;
- **directional pan** — дешёвая оценка направления движения камеры (4 направления);
- **static‑detail protection** — HUD/текст/мелкие детали не замыливаются;
- **neighborhood color clipping** — итоговый цвет остаётся в границах соседних пикселей,
  чтобы не появлялись пятна и разрывы.

Константы по умолчанию совпадают с `jni/config.cpp`:

| Параметр          | Значение | Роль                                   |
|-------------------|----------|----------------------------------------|
| `diff_threshold`  | 0.055    | порог чувствительности к движению       |
| `diff_softness`   | 0.18     | ширина плавного перехода над порогом    |
| `motion_strength` | 0.85     | насколько сильно движение гасит blend   |
| `blur_radius`     | 1        | мягкое сглаживание в зонах движения     |

В приложении ползунок **«Сила сглаживания движения»** меняет `motion_strength`, а переключатель
**2x / 3x / 4x** — сколько промежуточных кадров генерировать между каждой парой.

## Сборка APK через GitHub Actions (без установки чего‑либо локально)

1. Загрузите проект в репозиторий на GitHub.
2. Откройте вкладку **Actions** и при необходимости включите workflow.
3. Запустите workflow **Build APK** (кнопка *Run workflow*) — или просто сделайте `git push`.
4. После завершения скачайте artifact **gpp-frc-video-debug** — внутри готовый `app-debug.apk`.

### Автоматический релиз

Отправьте тег вида `v1.0`:

```bash
git tag v1.0
git push origin v1.0
```

Workflow **Release APK** соберёт APK и прикрепит его к новому GitHub Release автоматически.

## Локальная сборка

Требуется Android Studio (Giraffe+) или JDK 17 + Android SDK.

```bash
# через Android Studio: просто открыть проект и Run
# или из консоли (Gradle сам подтянется):
gradle assembleDebug
# готовый файл: app/build/outputs/apk/debug/app-debug.apk
```

> Wrapper‑jar в репозиторий не кладётся. Android Studio и CI создают/скачивают Gradle сами.
> Если хотите `./gradlew` локально — выполните один раз `gradle wrapper`.

## Установка

1. Скопируйте `app-debug.apk` на телефон.
2. Разрешите установку из неизвестных источников.
3. Установите и откройте приложение, выберите видео и нажмите **«Сделать плавнее»**.

## Требования

- Android 8.0 (API 26) и выше.
- Поддержка OpenGL ES 3.0 (есть практически на всех современных устройствах).
- Аппаратный кодек H.264 (есть на подавляющем большинстве устройств).

## Проверка алгоритма на ПК

В папке [`tools/`](tools/) лежит `blend_reference.py` — эталонная реализация того же
adaptive blend на Python/NumPy. Она позволяет прогнать алгоритм на десктопе и убедиться,
что логика расчёта кадров работает, без сборки APK:

```bash
pip install numpy opencv-python
python tools/blend_reference.py input.mp4 output.mp4 --factor 2
```

## Ограничения

- Это интерполяция по двум кадрам (без полного optical flow), поэтому на очень быстром
  и хаотичном движении возможны лёгкие артефакты — алгоритм намеренно гасит blend в таких
  зонах, чтобы не мылить картинку.
- DRM‑защищённое видео обрабатывать нельзя.
- Время обработки зависит от разрешения, длины ролика и мощности GPU телефона.

## Структура проекта

```text
gpp-frc-video/
├── .github/workflows/
│   ├── build.yml                 # CI: сборка debug APK -> artifact
│   └── release.yml               # CI: сборка APK -> GitHub Release по тегу
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/gppfrc/video/
│       │   ├── MainActivity.kt            # UI: выбор видео, прогресс, сохранение
│       │   ├── FrameInterpolator.kt       # decode -> blend -> encode пайплайн
│       │   └── gl/
│       │       ├── EglCore.kt             # EGL/GLES3 контекст
│       │       ├── WindowSurface.kt       # EGL-поверхность энкодера
│       │       ├── DecoderOutputSurface.kt# SurfaceTexture (OES) для декодера
│       │       ├── OesCopyProgram.kt      # OES -> 2D текстура
│       │       ├── PassProgram.kt         # вывод настоящего кадра
│       │       ├── BlendProgram.kt        # ПОРТ adaptive blend (blend.comp)
│       │       ├── FrameHistory.kt        # ping-pong prev/cur + FBO
│       │       └── GlUtil.kt
│       └── res/                           # layout, тема, иконка, строки
├── tools/
│   └── blend_reference.py        # эталон алгоритма для ПК
├── docs/ARCHITECTURE.md
├── build.gradle.kts / settings.gradle.kts / gradle.properties
└── LICENSE
```

## Лицензия

MIT — см. [LICENSE](LICENSE).
