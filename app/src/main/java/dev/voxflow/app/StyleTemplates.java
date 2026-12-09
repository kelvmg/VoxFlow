package dev.voxflow.app;

/**
 * Offline style templates for VariantEditActivity (10A).
 */
final class StyleTemplates {

    static final class Template {
        final StyleIcon icon;
        final int nameRes;
        final int subtitleRes;
        final int taskRes;

        Template(StyleIcon icon, int nameRes, int subtitleRes, int taskRes) {
            this.icon = icon;
            this.nameRes = nameRes;
            this.subtitleRes = subtitleRes;
            this.taskRes = taskRes;
        }
    }

    static final Template[] ALL = {
            new Template(StyleIcon.MAIL, R.string.style_tpl_email_name,
                    R.string.style_tpl_email_sub, R.string.style_tpl_email_task),
            new Template(StyleIcon.CHAT, R.string.style_tpl_chat_name,
                    R.string.style_tpl_chat_sub, R.string.style_tpl_chat_task),
            new Template(StyleIcon.FLAG, R.string.style_tpl_task_name,
                    R.string.style_tpl_task_sub, R.string.style_tpl_task_task),
            new Template(StyleIcon.NOTEBOOK, R.string.style_tpl_meeting_name,
                    R.string.style_tpl_meeting_sub, R.string.style_tpl_meeting_task),
            new Template(StyleIcon.BULB, R.string.style_tpl_summary_name,
                    R.string.style_tpl_summary_sub, R.string.style_tpl_summary_task),
            new Template(StyleIcon.TEXT, R.string.variant_name_1,
                    R.string.style_tpl_tidy_sub, R.string.variant_task_1)
    };

    private StyleTemplates() {
    }
}
