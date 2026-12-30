# Архитектура VoxFlow

VoxFlow состоит из двух изолированных слоёв:
- **Android (Java, Material 3 Views)** отвечает за экранную клавиатуру (`RustInputMethodService`, `LetterKeyboardView`), диктофон и фоновую расшифровку (`RecorderService`, `TranscriptionService`, `AudioTranscriber`), заметки и зеркалирование в Markdown (`JournalStore`, `MarkdownMirror`), переводчик диалогов (`DialogueActivity`, `DialogueTts`), экраны настроек и необязательную сетевую постобработку текста.
- **Нативный слой (`src/*.rs`, `libvoxflow.so`)** захватывает звук микрофона с частотой 16 кГц моно (с ограничением буфера до 10 минут), обрезает краевую тишину (`src/endpoint.rs`), делит длинные записи по паузам (`src/audio.rs`) и выполняет локальное распознавание речи и извлечение голосовых профилей на устройстве.

Слои взаимодействуют через узкий контракт JNI (`src/ime.rs`, `src/models.rs`, `src/streaming_capture.rs`, `src/recorder.rs`, `src/dialogue.rs`, `src/memory.rs`; алгоритмы диаризации реализованы в `src/diarization.rs`). Единственной точкой системного голосового и буквенного ввода является `RustInputMethodService`.

## Основные экраны и подсистемы

| Направление | Ключевые классы | Назначение |
|---|---|---|
| Главный экран | `HomeActivity`, `HomeTabSearchState`, `HomeListAudioPlayer` | Вкладки записей, заметок, диалогов и настроек, независимый поиск по вкладкам, встроенное предпрослушивание списка и сводка готовности |
| Клавиатура (IME) | `RustInputMethodService`, `LetterKeyboardView`, `ImeDeleteSlideSession`, `ImeFixObservationTracker`, `ImeDeferredCommit`, `ImeStyleSessionRouter`, `ImeSheetController`, `EditorTarget`, `StreamingComposition` | Голосовая панель M2 и буквенная клавиатура A2 (RU/EN, Caps Lock, `#+=` с запятой, DeleteSlide, свайп-пробел, переключение системной клавиатуры по удержанию глобуса), привязка к полю, правила стилей по приложениям и обучение на правках |
| Диктофон и расшифровка | `RecorderService`, `RecorderActivity`, `RecordingDetailActivity`, `TranscriptionService`, `VoxFlowJobQueue`, `AudioTranscriber`, `AudioChunker` | Фоновая запись аудио, очередь расшифровки с отменой и восстановлением, единый потоковый декодер 16 кГц с оконным режимом (`decodeWindows`) и динамическим лимитом памяти для диаризации |
| Заметки и зеркало Markdown | `JournalStore`, `NoteEditorActivity`, `MarkdownMirror`, `JournalMarkdownFormatter`, `DataTransferActivity` | Локальное хранилище SQLite, экспорт и синхронизация заметок/записей в папку пользователя (SAF) с проверкой принадлежности файлов и привязкой реестра к дереву папок |
| Диалог-переводчик | `DialogueActivity`, `DialogueDetailActivity`, `DialogueTts` | Двусторонний голосовой переводчик с локальным распознаванием и системным TTS |
| Аудиоарбитраж и фокус | `MicrophoneArbiter`, `AudioFocusPauser` | Единый арбитр микрофона и воспроизведения с токен-арендой для отдельных плееров (`tryAcquirePlaybackLease`), освобождением отклонённых запросов аудиофокуса и реакцией на отключение гарнитуры |
| Модели и память | `App`, `NativeMemoryTrimmer`, `ModelCatalog`, `ModelDownloader`, `ModelImport`, `ModelStore`, `ModelsActivity` | Скачивание моделей с проверкой размера и SHA-256, атомарные `.part`-файлы, асинхронный прогрев старта и сброс неактивных нативных кэшей по `onTrimMemory` |
| Обработка, стили и словарь | `ProcessingActivity`, `ConnectionActivity`, `VariantsActivity`, `CommonRulesActivity`, `GlossaryActivity`, `AppStyleRulesActivity`, `PostProcessor` | Настройка сервера и модели, общие правила, 4 слота стилей, словарь терминов и правила обработки по приложениям |

## Выбор речевой модели и нативное распознавание

В разделе «Речевая модель» пользователь скачивает и активирует модель для клавиатуры. Для обычной модели `ModelStore` записывает имя файла в `files/active_model`. При выборе потоковой модели `StreamingSettings` включает потоковый режим, сохраняя прежнюю обычную модель для быстрого возврата.

| Режим | Движок и модели | Основные файлы |
|---|---|---|
| Обычная диктовка | Модели GGUF через `transcribe.cpp` (с локальной подсказкой терминов из `files/model_glossary` для архитектур с `Feature::Vocabulary`), `GigaAM v4 CTC` через ONNX Runtime (префиксный лучевой поиск с подсказками словаря `PhraseBoost`) и `GigaAM Multilingual v2 RNN-T` через ONNX Runtime | `src/voice_session.rs`, `src/engine.rs`, `src/gigaam_ctc.rs`, `src/phrase_boost.rs`, `src/gigaam_multilingual.rs` |
| Потоковая диктовка | `GigaAM v4 RNN-T` (шаг 320 мс, INT8) через ONNX Runtime с живым черновиком в поле ввода, локальной BPE-подсказкой терминов и единым общим кэшем потокового движка для клавиатуры, диалогов и диктофона | `src/streaming_capture.rs`, `src/streaming.rs`, `src/phrase_boost.rs`, `src/streaming_mel.rs`, `StreamingComposition.java` |
| Каталог и целостность | Встроенный каталог с размерами и SHA-256, атомарные `.part`-файлы и блокировка целевого пути | `assets/models.json`, `ModelCatalog.java`, `ModelDownloader.java`, `ModelImport.java`, `ModelStore.java` |

Подробности проверки контрольных сумм и структуры пакетов описаны в [документации каталога моделей](model-catalog.md).

## Путь диктовки и защита от гонок

1. **Изоляция сессии записи (`capture_id`)**: при старте записи `RustInputMethodService` выделяет монотонный идентификатор `capture_id` и фиксирует целевое поле (`EditorTarget`). Сессионные обратные вызовы из Rust (`onTextTranscribed`, `onCaptureError`, `onCaptureStatus`, `onStreamingResult`) возвращают этот `capture_id`, поэтому запоздалый результат отменённой или предыдущей записи отбрасывается. Общие уведомления сервиса (`onAudioLevel` для индикатора волны и `onStatusUpdate` для состояния загрузки модели) передаются отдельно без привязки к `capture_id`.
2. **Стилизация текста (`PostProcessor`)**: если включена фоновая обработка и поле не является парольным, итоговая расшифровка передаётся на настроенный сервер вместе с общими правилами, задачей выбранного стиля и словарём терминов (`VariantStore`). В обычном режиме текст вставляется после ответа сервера (при сбое вставляется исходная расшифровка). В потоковом режиме черновик уже находится в поле, поэтому замена выполняется только после проверки совпадения целевого поля и исходного фрагмента (`InsertedFragment`).
3. **Отложенная вставка (`ImeDeferredCommit`)**: если фокус покинул редактор до завершения распознавания, результат сохраняется в `ImeDeferredCommit` с проверкой номера диктовки, целевого поля, выделения и актуальности эпох согласия обработки и перевода. При отзыве согласия используется исходный локальный текст.
4. **Эпоха согласия против ручной проверки**: фоновые запросы диктовки проверяют эпохи согласия (`PostProcessingSettings.getConsentEpoch()`, `PostProcessingSettings.getGlobalRevocationEpoch()`, `TranslationSettings.epoch()` и `PostProcessor.isConsentWithdrawn()`) до открытия соединения, перед отправкой, при чтении и перед вставкой.

## Границы приватности и безопасности

- **Звук остаётся на устройстве**: ни один сетевой клиент не имеет доступа к аудиопотоку или буферу сэмплов.
- **Запрет облачного автобэкапа**: в `AndroidManifest.xml` заданы `allowBackup="false"`, `fullBackupContent` и `dataExtractionRules`, исключающие утечку базы записей, настроек и ключей в облачный бэкап.
- **Парольные поля (`isPasswordEditor` / `dictationSensitive`)**: в полях паролей и при переходе через них во время диктовки сетевая постобработка, перевод и локальное обучение на правках полностью блокируются.
- **Флаг `IME_FLAG_NO_PERSONALIZED_LEARNING`**: отключает локальное обучение на правках (`DictationFixStore`) для конкретного поля ввода, не изменяя самостоятельно настройки сетевой постобработки для непарольных полей.
- **Привязка ключа к хосту (`SecretStore`, `KeyBinding`)**: ключ API шифруется через Android Keystore (AES-GCM) единой парой `{нормализованный_хост, ключ}`. Смена сервера никогда не переносит ключ на другой домен.
- **Безопасный импорт по ссылкам (`HttpsTextFetcher`)**: загрузка словарей и профилей по URL разрешена исключительно по схеме `https://`, ограничена объёмом 256 КиБ и вручную проверяет каждый HTTP-редирект.
- **Безопасное зеркалирование (`MarkdownMirror`)**: перезапись и удаление файлов в выбранной папке выполняются только после подтверждения принадлежности документа VoxFlow по заголовку YAML и привязки к текущему дереву SAF.
- **Переносимый профиль без секретов (`VoxFlowProfile`)**: экспорт и импорт `voxflow-profile.json` передаёт только стили, общие правила и словарь терминов. Адрес сервера, имя модели и ключи API в файл профиля не записываются и из него не читаются.
