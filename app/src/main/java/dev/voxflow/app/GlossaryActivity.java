package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class GlossaryActivity extends AppCompatActivity {
    private EditText query;
    private TextView count;
    private TextView empty;
    private ArrayAdapter<String> adapter;
    private String[] lines = {};
    private final List<Integer> sorted = new ArrayList<>();
    private final List<Integer> visible = new ArrayList<>();
    private final ActivityResultLauncher<Intent> editor = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    query.setText(result.getData().getStringExtra(GlossaryTermActivity.TEXT));
                    query.setSelection(query.length());
                }
            });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_glossary);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        query = findViewById(R.id.glossary_query);
        count = findViewById(R.id.glossary_count);
        empty = findViewById(R.id.glossary_empty);
        ListView list = findViewById(R.id.glossary_list);
        adapter = new ArrayAdapter<>(this, R.layout.item_glossary_term);
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        list.setOnItemClickListener((parent, view, position, id) -> openEditor(visible.get(position)));
        findViewById(R.id.glossary_add).setOnClickListener(v -> openEditor(-1));
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { filter(); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        lines = VariantStore.getGlossary(this).split("\n", -1);
        sorted.clear();
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) sorted.add(i);
        }
        Collator order = Collator.getInstance(getResources().getConfiguration().getLocales().get(0));
        sorted.sort((a, b) -> order.compare(lines[a].trim(), lines[b].trim()));
        filter();
    }

    private void filter() {
        String needle = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        visible.clear();
        adapter.setNotifyOnChange(false);
        adapter.clear();
        for (int index : sorted) {
            String term = lines[index].trim();
            if (term.toLowerCase(Locale.ROOT).contains(needle)) {
                visible.add(index);
                adapter.add(term);
            }
        }
        empty.setText(needle.isEmpty() ? R.string.glossary_empty : R.string.glossary_no_matches);
        count.setText(getString(needle.isEmpty() ? R.string.glossary_total : R.string.glossary_matches,
                visible.size()));
        adapter.notifyDataSetChanged();
    }

    private void openEditor(int index) {
        Intent intent = new Intent(this, GlossaryTermActivity.class);
        intent.putExtra(GlossaryTermActivity.INDEX, index);
        intent.putExtra(GlossaryTermActivity.TEXT, index < 0 ? query.getText().toString().trim() : lines[index]);
        editor.launch(intent);
    }
}
