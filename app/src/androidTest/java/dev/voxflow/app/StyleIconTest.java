package dev.voxflow.app;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

import androidx.test.core.app.ApplicationProvider;
import org.junit.Before;
import org.junit.Test;

public class StyleIconTest {
    private Context context;
    private SharedPreferences prefs;

    @Before
    public void setUp() {
        Context app = ApplicationProvider.getApplicationContext();
        prefs = app.getSharedPreferences("style_icon_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        context = new ContextWrapper(app) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return prefs;
            }
        };
    }

    @Test
    public void legacySymbolSurvivesEditsUntilReplaced() {
        prefs.edit().putString("1_emoji", "🚀").putString("1_prompt", "Keep this instruction").commit();
        assertNull(VariantStore.getIcon(context, 1));
        VariantStore.save(context, 1, "Office", null, "Keep this instruction", true);
        assertEquals("2 🚀", VariantStore.shortLabel(context, 1).toString());
        VariantStore.save(context, 1, "Office", StyleIcon.MAIL, "Keep this instruction", true);
        assertEquals(StyleIcon.MAIL, VariantStore.getIcon(context, 1));
        assertFalse(prefs.contains("1_emoji"));
        assertEquals("Keep this instruction", VariantStore.legacyPrompt(context, 1));
        assertEquals(0, VariantStore.getSelected(context));
    }

    @Test
    public void explicitlyEmptySymbolAndDefaultAreDistinct() {
        prefs.edit().putString("0_emoji", "").commit();
        assertEquals("1", VariantStore.shortLabel(context, 0).toString());
        prefs.edit().remove("0_emoji").commit();
        assertEquals(StyleIcon.TEXT, VariantStore.getIcon(context, 0));
        Spanned label = (Spanned) VariantStore.namedLabel(context, 0);
        assertEquals(1, label.getSpans(0, label.length(), ReplacementSpan.class).length);
    }
}
