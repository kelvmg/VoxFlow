package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Arrays;
import java.util.List;

/**
 * Built-in Plaud-style AI analysis templates for voice recordings and notes.
 * All prompts strictly preserve facts, numbers, negations, names, and dates,
 * and never invent details absent from the source text.
 */
final class JournalAiTemplates {
    static final String ID_MEETING = "meeting";
    static final String ID_TASKS = "tasks";
    static final String ID_BRIEF = "brief";
    static final String ID_CLEAN = "clean";
    static final String ID_CUSTOM = "custom";

    private static final String PREFS = "journal_ai_templates";
    private static final String KEY_LAST_CUSTOM = "last_custom_prompt";

    static final class Template {
        final String id;
        final int labelRes;
        final String instruction;

        Template(String id, int labelRes, String instruction) {
            this.id = id;
            this.labelRes = labelRes;
            this.instruction = instruction;
        }
    }

    static final List<Template> BUILTIN = Arrays.asList(
            new Template(
                    ID_MEETING,
                    R.string.ai_tpl_meeting,
                    "Сделай структурированный конспект встречи по тексту ниже. "
                            + "Сохрани все факты, числа, даты, имена, отрицания и договорённости без выдумывания новых. "
                            + "Если в исходном тексте есть таймкоды вида [MM:SS], обязательно указывай релевантный таймкод [MM:SS] "
                            + "рядом с ключевыми темами, договорённостями и задачами (бери таймкоды только из текста, не выдумывай их). "
                            + "Оформи ответ на языке исходного текста по блокам:\n"
                            + "1. Главная суть (1-2 предложения)\n"
                            + "2. Ключевые договорённости (списком с [MM:SS], если есть)\n"
                            + "3. Задачи и следующие шаги (в формате «- [ ] [MM:SS] задача», с ответственными и сроками, если упоминались)\n"
                            + "4. Открытые вопросы (если есть)\n"
                            + "Не используй длинное тире. Верни только готовый конспект без вводных слов."),
            new Template(
                    ID_TASKS,
                    R.string.ai_tpl_tasks,
                    "Извлеки из текста ниже все задачи, поручения, обещания и дела. "
                            + "Сохрани точные числа, даты, имена и отрицания. Ничего не придумывай. "
                            + "Если в тексте есть таймкоды [MM:SS], ставь соответствующий [MM:SS] в начале пункта задачи (только реальные таймкоды из текста). "
                            + "Оформи на языке исходного текста в виде списка чеклиста «- [ ] ...». "
                            + "Если задач нет, коротко напиши об этом. Не используй длинное тире. Верни только список."),
            new Template(
                    ID_BRIEF,
                    R.string.ai_tpl_brief,
                    "Сожми текст ниже до 3-5 самых важных тезисов списком «- ...». "
                            + "Если в тексте есть таймкоды [MM:SS], указывай таймкод [MM:SS] у каждого тезиса (только реальные таймкоды из текста). "
                            + "Сохрани ключевые факты, числа, имена и отрицания без искажений и домыслов. "
                            + "Ответь на языке исходного текста, без длинного тире и без вступления."),
            new Template(
                    ID_CLEAN,
                    R.string.ai_tpl_clean,
                    "Приведи текст ниже в чистый, аккуратный письменный вид: убери слова-паразиты, заминки, "
                            + "повторы, технические таймкоды в квадратных скобках, расставь знаки препинания и разбей на логичные абзацы. "
                            + "Сохрани полный смысл, тон, отрицания, числа, имена и факты. Не сокращай и не добавляй ничего от себя. "
                            + "Ответь на языке исходного текста, без длинного тире. Верни только отредактированный текст.")
    );

    private JournalAiTemplates() {}

    static Template byId(String id) {
        if (id == null) return BUILTIN.get(0);
        for (Template t : BUILTIN) {
            if (t.id.equals(id)) return t;
        }
        return BUILTIN.get(0);
    }

    static String getLastCustomInstruction(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getString(KEY_LAST_CUSTOM, "");
    }

    static void saveLastCustomInstruction(Context context, String instruction) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_CUSTOM, instruction == null ? "" : instruction.trim())
                .apply();
    }

    /**
     * Composes the prompt template passed into {@link PostProcessor}, optionally
     * injecting timestamped bookmarks placed by the user during the recording.
     */
    static String buildPromptTemplate(String instruction, List<RecorderMark> marks) {
        StringBuilder sb = new StringBuilder();
        sb.append(instruction == null ? "" : instruction.trim());
        if (marks != null && !marks.isEmpty()) {
            sb.append("\n\nВажные метки, которые пользователь отметил во время записи (обязательно учти их):");
            for (RecorderMark m : marks) {
                if (m == null) continue;
                sb.append("\n- [").append(RecorderMark.formatTime(m.timeMs)).append("]");
                if (m.label != null && !m.label.trim().isEmpty()) {
                    sb.append(" ").append(m.label.trim());
                }
            }
        }
        sb.append("\n\nИсходный текст:\n${output}");
        return sb.toString();
    }
}
