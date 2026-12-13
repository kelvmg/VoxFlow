package dev.voxflow.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Offline bilingual (Russian & English) help articles and What's New items
 * for VoxFlow 0.40.0. Always available without network access.
 */
final class HelpArticles {
    static final class Article {
        final String id;
        final String titleRu;
        final String titleEn;
        final String bodyRu;
        final String bodyEn;

        Article(String id, String titleRu, String titleEn, String bodyRu, String bodyEn) {
            this.id = id;
            this.titleRu = titleRu;
            this.titleEn = titleEn;
            this.bodyRu = bodyRu;
            this.bodyEn = bodyEn;
        }

        String title(boolean ru) {
            return ru ? titleRu : titleEn;
        }

        String body(boolean ru) {
            return ru ? bodyRu : bodyEn;
        }
    }

    static final class ReleaseHighlight {
        final String topicId;
        final int iconRes;
        final String titleRu;
        final String titleEn;
        final String subtitleRu;
        final String subtitleEn;

        ReleaseHighlight(String topicId, int iconRes, String titleRu, String titleEn,
                         String subtitleRu, String subtitleEn) {
            this.topicId = topicId;
            this.iconRes = iconRes;
            this.titleRu = titleRu;
            this.titleEn = titleEn;
            this.subtitleRu = subtitleRu;
            this.subtitleEn = subtitleEn;
        }
    }

    private HelpArticles() {}

    static boolean isRussian(Locale locale) {
        return locale != null && "ru".equalsIgnoreCase(locale.getLanguage());
    }

    static List<Article> all() {
        List<Article> list = new ArrayList<>();
        list.add(new Article(
                "quickstart",
                "Быстрый старт",
                "Quick start",
                "Четыре шага до полной готовности:\n\n"
                        + "1. Выберите и скачайте локальную модель речи.\n"
                        + "2. Включите клавиатуру VoxFlow в настройках Android.\n"
                        + "3. Выберите VoxFlow текущей клавиатурой.\n"
                        + "4. Разрешите доступ к микрофону.\n\n"
                        + "Чтение заметок, ручной ввод и запись аудио без расшифровки доступны сразу, даже до завершения настройки.",
                "Four steps to get started:\n\n"
                        + "1. Choose and download an on-device speech model.\n"
                        + "2. Enable the VoxFlow keyboard in Android settings.\n"
                        + "3. Select VoxFlow as the active keyboard.\n"
                        + "4. Allow microphone access.\n\n"
                        + "Reading notes, manual typing, and audio-only recording work immediately even before setup finishes."));

        list.add(new Article(
                "dictation",
                "Диктовка и клавиатура",
                "Dictation & keyboard",
                "Клавиатура VoxFlow распознаёт речь на телефоне. В буквенном режиме нажмите клавишу «Ритм» для голосового ввода или удерживайте её, чтобы открыть настройки.\n\n"
                        + "Разные цвета и формы волн показывают этап работы: локальная запись, локальное распознавание, сетевое оформление или перевод. Если сервер недоступен, распознанный текст сохраняется в поле, а клавиша восстановления позволяет повторить обработку.",
                "The VoxFlow keyboard recognizes speech on your phone. Tap the Rhythm key in letter mode to start voice input, or long-press it to open settings.\n\n"
                        + "Distinct wave shapes and colors indicate local recording, on-device transcription, text styling, or translation. If the server is unreachable, the recognized text stays in the field and the recovery key lets you retry."));

        list.add(new Article(
                "recordings",
                "Записи и расшифровка",
                "Recordings & transcription",
                "Диктофон записывает звук в фоновом режиме и поддерживает постановку меток во время записи и на паузе. При телефонном звонке запись ставится на паузу и после завершения звонка ждёт вашего нажатия «Продолжить».\n\n"
                        + "Расшифровка и определение участников выполняются в фоновой очереди на телефоне и уступают живой диктовке. Внешние аудиофайлы можно импортировать через системный выбор: до 15 минут и 100 МБ для расшифровки, либо сохранить только аудио.\n\n"
                        + "Удаление всей записи можно отменить в течение 15 секунд. Удаление только аудиофайла необратимо и сохраняет текст, задачи и метки.",
                "The recorder captures audio in the background and lets you place bookmarks while recording or paused. During a phone call, recording pauses and stays paused after the call until you tap Resume.\n\n"
                        + "Transcription and speaker separation run in a background on-device queue and yield to interactive dictation. External audio files can be imported via the system picker: up to 15 minutes and 100 MB for transcription, or saved as audio only.\n\n"
                        + "Deleting a whole recording can be undone for 15 seconds. Removing only the audio file is permanent while preserving transcript, tasks, and bookmarks."));

        list.add(new Article(
                "notes",
                "Заметки и Markdown",
                "Notes & Markdown",
                "Заметки хранят чистый Markdown: заголовки, списки, таблицы, блоки кода и интерактивные задачи. В режиме чтения доступны оглавление, сворачивание разделов H2 и поиск по заметке.\n\n"
                        + "При редактировании черновик сохраняется локально, чтобы не потерять текст при звонке или повороте экрана. Перед ИИ-обработкой всей заметки всегда показывается адресат и состав данных. Если текст изменился во время ожидания, откроется построчное сравнение «Отправлено» и «Сейчас».",
                "Notes store plain Markdown: headings, lists, tables, code blocks, and interactive checklists. Reading mode provides an outline, collapsible H2 sections, and in-note search.\n\n"
                        + "While editing, drafts are saved locally so text is not lost across calls or configuration changes. AI processing of a whole note always asks for confirmation with the destination and payload details. If the note changed while waiting, a line-by-line comparison of Sent vs Now protects your edits."));

        list.add(new Article(
                "dialogues",
                "Диалоги и перевод",
                "Dialogues & translation",
                "Переводчик диалогов работает в ленте и в режиме «лицом к лицу» с отдельной моделью речи для каждой стороны. Новый и продолженный разговор начинается с выключенной автоозвучкой; выбор действует до конца сеанса.\n\n"
                        + "При продолжении сохранённого диалога старая история не отправляется на сервер: сетевой контекст (до 3 переведённых пар) начинается с новых фраз после явного согласия. Неудавшуюся фразу из истории можно перевести отдельно без контекста.",
                "Dialogue translator supports feed and face-to-face modes with an independent speech model per side. New and resumed sessions start with auto-speak off; toggling it applies until the session ends.\n\n"
                        + "Resuming a saved dialogue never sends prior history to the server: network context (up to 3 translated pairs) starts from new turns after explicit consent. Any failed turn in history can be retried individually with zero context."));

        list.add(new Article(
                "models",
                "Модели речи",
                "Speech models",
                "Выберите режим по моменту появления текста: потоковая модель выводит слова сразу во время речи, обычная модель распознаёт после остановки и поддерживает больше языков.\n\n"
                        + "Все модели работают полностью на телефоне. При ошибке загрузки или нехватке места текущая рабочая модель сохраняется.",
                "Choose by when text appears: streaming models display words while you speak, while batch models transcribe after you stop and support more languages.\n\n"
                        + "All speech models run completely on-device. If a download fails or storage is low, your current active model remains intact."));

        list.add(new Article(
                "processing",
                "Обработка и сервер",
                "Processing & server",
                "Режимы диктовки: «Как есть» (только локально), «Оформить» (выбранный стиль, правила и словарь) и «Перевести» (последовательно оформление и перевод).\n\n"
                        + "Настройки стилей, правил и словаря можно перенести профилем .json без адреса и ключа сервера. Ключ API всегда привязан к конкретному хосту и никогда не переносится на другой адрес.",
                "Dictation modes: As is (fully local), Style (selected style, common rules, and glossary), and Translate (styling followed by translation).\n\n"
                        + "Styles, rules, and glossary can be transferred via a .json profile without server address or API key. API keys stay strictly bound to their original host."));

        list.add(new Article(
                "privacy",
                "Передача данных",
                "Data transfer",
                "Распознавание речи, аудиозаписи, база голосов и оригиналы заметок не покидают телефон.\n\n"
                        + "На сервер ИИ уходит только текст и только после вашего явного согласия для выбранного хоста и модели. Вместе с текстом могут передаваться инструкция стиля и словарь (если заполнен), а в диалогах до 3 предыдущих переведённых фраз текущего сеанса. Согласия можно сбросить в любой момент в «Настройки → Передача данных».",
                "Speech recognition, audio files, voice profiles, and note originals stay on your phone.\n\n"
                        + "Only text is sent to your chosen AI server, and only after explicit consent for that host and model. Style instructions and non-empty glossary terms may accompany text processing; dialogues may include up to 3 prior translated pairs from the current session. You can reset consents anytime in Settings -> Data transfer."));

        list.add(new Article(
                "troubleshooting",
                "Если что-то не работает",
                "Troubleshooting",
                "• Микрофон занят: проверьте, не активна ли запись или пауза диктофона в верхней плашке.\n"
                        + "• Нет голоса озвучки: откройте системные настройки синтеза речи и установите языковой пакет, затем вернитесь в VoxFlow.\n"
                        + "• Потерян доступ к папке Markdown: откройте «Настройки → Копии Markdown» и нажмите «Вернуть доступ». Оригиналы внутри VoxFlow не пропадают.\n"
                        + "• Расшифровка прервана системой: откройте запись и нажмите «Повторить».",
                "• Microphone busy: check whether the recorder is active or paused in the top live banner.\n"
                        + "• Missing TTS voice: open Android TTS settings, install the language voice data, and return to VoxFlow.\n"
                        + "• Lost Markdown folder access: open Settings -> Markdown copies and tap Restore access. Originals inside VoxFlow remain safe.\n"
                        + "• Transcription interrupted by the system: open the recording and tap Retry."));
        return list;
    }

    static List<Article> search(String query, boolean ru) {
        List<Article> all = all();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return all;
        List<Article> out = new ArrayList<>();
        for (Article a : all) {
            if (a.title(ru).toLowerCase(Locale.ROOT).contains(needle)
                    || a.body(ru).toLowerCase(Locale.ROOT).contains(needle)) {
                out.add(a);
            }
        }
        return out;
    }

    static Article findById(String id) {
        if (id == null) return null;
        for (Article a : all()) {
            if (a.id.equals(id)) return a;
        }
        return null;
    }

    static List<ReleaseHighlight> whatsNew040() {
        List<ReleaseHighlight> list = new ArrayList<>();
        list.add(new ReleaseHighlight(
                "recordings",
                R.drawable.vf_contour_recordings,
                "Записи",
                "Recordings",
                "Импорт и фоновая расшифровка",
                "Audio import & background transcription"));
        list.add(new ReleaseHighlight(
                "notes",
                R.drawable.vf_contour_notes,
                "Заметки",
                "Notes",
                "Черновики и сравнение правок",
                "Draft recovery & conflict diff"));
        list.add(new ReleaseHighlight(
                "dialogues",
                R.drawable.vf_contour_dialogs,
                "Диалоги",
                "Dialogues",
                "Перевод отдельной фразы",
                "Single-phrase translation from history"));
        return list;
    }
}
