package dev.voxflow.app;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

import java.util.List;
import java.util.Locale;

/**
 * Offline bilingual Help center with article-only search, contextual topic
 * deep-linking, and clean return to the interrupted user action.
 */
public class HelpActivity extends AppCompatActivity {
    public static final String EXTRA_TOPIC_ID = "help_topic_id";
    public static final String EXTRA_RETURN_LABEL = "help_return_label";

    private static final String STATE_TOPIC_ID = "state_topic_id";
    private static final String STATE_QUERY = "state_query";

    private TextView titleView;
    private View listPanel;
    private View articlePanel;
    private EditText searchInput;
    private LinearLayout articlesContainer;
    private TextView emptyView;
    private TextView articleBodyView;
    private MaterialButton returnButton;

    private boolean russian;
    private String currentTopicId = null;
    private String returnLabel = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_help);

        russian = HelpArticles.isRussian(Locale.getDefault());
        titleView = findViewById(R.id.txt_help_title);
        listPanel = findViewById(R.id.help_list_panel);
        articlePanel = findViewById(R.id.help_article_panel);
        searchInput = findViewById(R.id.input_help_search);
        articlesContainer = findViewById(R.id.help_articles_container);
        emptyView = findViewById(R.id.txt_help_empty);
        articleBodyView = findViewById(R.id.txt_help_article_body);
        returnButton = findViewById(R.id.btn_help_return);

        TextView versionView = findViewById(R.id.txt_help_version);
        versionView.setText(appVersionName());

        findViewById(R.id.btn_back).setOnClickListener(v -> handleBackNavigation());
        findViewById(R.id.row_help_whats_new).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, WhatsNewActivity.class));
        });
        returnButton.setOnClickListener(v -> finish());

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleBackNavigation();
            }
        });

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                renderArticles(s == null ? "" : s.toString());
            }
        });

        returnLabel = getIntent().getStringExtra(EXTRA_RETURN_LABEL);
        if (savedInstanceState != null) {
            currentTopicId = savedInstanceState.getString(STATE_TOPIC_ID, null);
            String q = savedInstanceState.getString(STATE_QUERY, "");
            if (!q.isEmpty()) searchInput.setText(q);
        } else {
            currentTopicId = getIntent().getStringExtra(EXTRA_TOPIC_ID);
        }

        renderArticles(searchInput.getText() == null ? "" : searchInput.getText().toString());
        if (currentTopicId != null) {
            HelpArticles.Article found = HelpArticles.findById(currentTopicId);
            if (found != null) {
                openArticle(found);
            } else {
                currentTopicId = null;
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (currentTopicId != null) outState.putString(STATE_TOPIC_ID, currentTopicId);
        if (searchInput != null && searchInput.getText() != null) {
            outState.putString(STATE_QUERY, searchInput.getText().toString());
        }
    }

    private void handleBackNavigation() {
        if (currentTopicId != null && getIntent().getStringExtra(EXTRA_TOPIC_ID) == null) {
            currentTopicId = null;
            titleView.setText(R.string.help_title);
            articlePanel.setVisibility(View.GONE);
            listPanel.setVisibility(View.VISIBLE);
            return;
        }
        finish();
    }

    private void renderArticles(String query) {
        articlesContainer.removeAllViews();
        List<HelpArticles.Article> matches = HelpArticles.search(query, russian);
        emptyView.setVisibility(matches.isEmpty() ? View.VISIBLE : View.GONE);
        articlesContainer.setVisibility(matches.isEmpty() ? View.GONE : View.VISIBLE);

        float d = getResources().getDisplayMetrics().density;
        int onSurface = MaterialColors.getColor(articlesContainer,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);
        int muted = MaterialColors.getColor(articlesContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        int dividerColor = MaterialColors.getColor(articlesContainer,
                com.google.android.material.R.attr.colorOutlineVariant, 0xFFDADBD2);

        TypedValue ripple = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);

        boolean searching = query != null && !query.trim().isEmpty();
        if (searching) {
            LinearLayout card = makeHelpGroupCard(d, false);
            for (int i = 0; i < matches.size(); i++) {
                card.addView(buildArticleRow(matches.get(i), d, onSurface, muted, ripple.resourceId));
                if (i + 1 < matches.size()) {
                    card.addView(makeHelpDivider(d, dividerColor));
                }
            }
            articlesContainer.addView(card);
        } else {
            int[] groupTitles = {
                    R.string.help_group_start,
                    R.string.help_group_work,
                    R.string.help_group_privacy
            };
            String[][] groupIds = {
                    {"quickstart", "dictation", "models"},
                    {"recordings", "notes", "dialogues"},
                    {"processing", "privacy", "troubleshooting"}
            };
            for (int g = 0; g < groupTitles.length; g++) {
                List<HelpArticles.Article> groupItems = new java.util.ArrayList<>();
                for (String id : groupIds[g]) {
                    for (HelpArticles.Article a : matches) {
                        if (id.equals(a.id)) {
                            groupItems.add(a);
                            break;
                        }
                    }
                }
                if (groupItems.isEmpty()) continue;

                TextView header = new TextView(this);
                LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                hlp.topMargin = Math.round((g == 0 ? 2 : 14) * d);
                hlp.bottomMargin = Math.round(6 * d);
                hlp.setMarginStart(Math.round(4 * d));
                header.setLayoutParams(hlp);
                header.setText(groupTitles[g]);
                header.setTextColor(muted);
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                header.setTypeface(null, android.graphics.Typeface.BOLD);
                articlesContainer.addView(header);

                LinearLayout card = makeHelpGroupCard(d, false);
                for (int i = 0; i < groupItems.size(); i++) {
                    card.addView(buildArticleRow(groupItems.get(i), d, onSurface, muted, ripple.resourceId));
                    if (i + 1 < groupItems.size()) {
                        card.addView(makeHelpDivider(d, dividerColor));
                    }
                }
                articlesContainer.addView(card);
            }
        }
    }

    private LinearLayout makeHelpGroupCard(float d, boolean marginBottom) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_group_card);
        card.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (marginBottom) lp.bottomMargin = Math.round(10 * d);
        card.setLayoutParams(lp);
        return card;
    }

    private View makeHelpDivider(float d, int dividerColor) {
        View divider = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d)));
        dlp.setMargins(Math.round(16 * d), 0, Math.round(16 * d), 0);
        divider.setLayoutParams(dlp);
        divider.setBackgroundColor(dividerColor);
        return divider;
    }

    private View buildArticleRow(HelpArticles.Article article, float d, int onSurface, int muted, int rippleRes) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Math.round(56 * d));
        row.setPadding(Math.round(16 * d), Math.round(12 * d), Math.round(16 * d), Math.round(12 * d));
        row.setClickable(true);
        row.setFocusable(true);
        if (rippleRes != 0) row.setBackgroundResource(rippleRes);

        ImageView icon = new ImageView(this);
        icon.setLayoutParams(new LinearLayout.LayoutParams(Math.round(22 * d), Math.round(22 * d)));
        icon.setImageResource(iconForArticle(article.id));
        icon.setColorFilter(onSurface);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon);

        TextView label = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(Math.round(14 * d));
        label.setLayoutParams(lp);
        label.setText(article.title(russian));
        label.setTextColor(onSurface);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.addView(label);

        ImageView chevron = new ImageView(this);
        chevron.setLayoutParams(new LinearLayout.LayoutParams(Math.round(18 * d), Math.round(18 * d)));
        chevron.setImageResource(R.drawable.vf_right);
        chevron.setColorFilter(muted);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(chevron);

        row.setOnClickListener(v -> {
            Haptics.keyTap(v);
            openArticle(article);
        });
        return row;
    }

    private int iconForArticle(String id) {
        if ("quickstart".equals(id)) return R.drawable.vf_list;
        if ("dictation".equals(id)) return R.drawable.vf_keys;
        if ("models".equals(id)) return R.drawable.ic_model;
        if ("recordings".equals(id)) return R.drawable.vf_contour_recordings;
        if ("notes".equals(id)) return R.drawable.vf_contour_notes;
        if ("dialogues".equals(id)) return R.drawable.vf_contour_dialogs;
        if ("processing".equals(id)) return R.drawable.vf_spark;
        if ("privacy".equals(id)) return R.drawable.ic_shield;
        if ("troubleshooting".equals(id)) return R.drawable.vf_warn;
        return R.drawable.vf_book;
    }

    private void openArticle(HelpArticles.Article article) {
        currentTopicId = article.id;
        titleView.setText(article.title(russian));
        articleBodyView.setText(article.body(russian));
        if (returnLabel != null && !returnLabel.trim().isEmpty()) {
            returnButton.setText(returnLabel);
            returnButton.setVisibility(View.VISIBLE);
        } else {
            returnButton.setVisibility(View.GONE);
        }
        listPanel.setVisibility(View.GONE);
        articlePanel.setVisibility(View.VISIBLE);
    }

    private String appVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null) {
                return pi.versionName.replace("-debug", "");
            }
        } catch (Exception ignored) {
        }
        return "0.40.1";
    }
}
