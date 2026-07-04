# Архитектура GPP FRC Video

Приложение выполняет офлайн frame‑rate up‑conversion видеофайла, используя тот же adaptive
temporal blend, что и Zygisk‑модуль `gpp_frc_repo`. Ниже — как устроен пайплайн.

## Общая схема

```
 MediaExtractor (video)
        │  сжатые сэмплы
        ▼
 MediaCodec decoder ──► Surface(SurfaceTexture, OES-текстура)
        │
        ▼  (OesCopyProgram, применяя ST-матрицу)
 2D RGBA8 текстура "cur"  ──► FrameHistory (ping-pong prev/cur, FBO)
        │
        ├─ настоящий кадр  ─────────────► PassProgram ─┐
        │                                              │
        └─ prev + cur ─► BlendProgram (adaptive) ──────┤ рендер в EGL window surface
                          t = k / multiplier            │  энкодера + presentation time
                                                        ▼
                                            MediaCodec encoder (H.264)
                                                        │
                                                        ▼
                                            MediaMuxer ──► output.mp4
                                                        ▲
                                       audio track (копия) из MediaExtractor
```

## Ключевые компоненты

### 1. EGL/GL контекст (`EglCore`, `WindowSurface`)
Создаётся один GLES3 контекст. EGL window surface оборачивает input‑surface энкодера
(`MediaCodec.createInputSurface()`). Атрибут `EGL_RECORDABLE_ANDROID` обязателен, иначе
поверхность энкодера не принимается.

### 2. Вход декодера (`DecoderOutputSurface`)
Внешняя OES‑текстура + `SurfaceTexture` + `Surface`. Декодер рендерит кадр в эту поверхность.
Колбэк `onFrameAvailable` доставляется на выделенный `HandlerThread` с Looper — иначе на
фоновом потоке без Looper он бы не срабатывал.

### 3. История кадров (`FrameHistory`)
Две 2D‑текстуры RGBA8 (prev/cur) и один FBO. Каждую итерацию текущий кадр рендерится
(`OesCopyProgram`) в свободную текстуру, предыдущая остаётся как история. Это нужно, потому что
adaptive blend читает оба кадра одновременно (`texelFetch`).

### 4. Генерация кадра (`BlendProgram`)
Прямой порт фрагментного шейдера из `jni/frame_gen.cpp`. Единственное отличие для видео —
`baseAlpha` используется как позиция интерполяции `t ∈ (0,1)`, что позволяет для 3x/4x
сгенерировать несколько промежуточных кадров (`t = k / multiplier`).

### 5. Тайминги
Настоящие кадры кодируются с их родными presentation time (`ptsUs`). Промежуточный кадр
между `prev` и `cur` получает `pts = prevPts + (curPts - prevPts) * t`. Так сохраняется
корректный, монотонно растущий порядок для энкодера и правильный pacing даже при переменном FPS.

### 6. Звук
Аудиодорожка копируется в выходной MP4 без перекодирования. Общая длительность видео
не меняется (мы удваиваем количество кадров, но не растягиваем время), поэтому звук остаётся
синхронным.

## Соответствие исходному проекту

| gpp_frc_repo (Zygisk)                     | GPP FRC Video (это приложение)             |
|-------------------------------------------|--------------------------------------------|
| Перехват `eglSwapBuffers` / `vkQueuePresentKHR` в реальном времени | Офлайн‑декод `MediaCodec` из файла        |
| История кадров в GL‑текстурах             | `FrameHistory` (те же 2D‑текстуры)         |
| `blend.comp` / `frame_gen.cpp`            | `BlendProgram.kt` (тот же шейдер)          |
| Один midpoint (2x)                        | 2x/3x/4x через `t = k / multiplier`        |
| Требует root + Zygisk                     | Обычное приложение, root не нужен          |
