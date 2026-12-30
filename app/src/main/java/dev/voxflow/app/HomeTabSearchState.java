package dev.voxflow.app;

import android.os.Bundle;

/**
 * Tracks independent search queries and open/closed header states for the three
 * searchable tabs in {@link HomeActivity} (Recordings, Notes, Dialogues).
 */
final class HomeTabSearchState {
    static final int SEARCHABLE_TAB_COUNT = 3;

    private final String[] queries = new String[]{"", "", ""};
    private final boolean[] searchOpen = new boolean[]{false, false, false};

    private static boolean isSearchableTab(int tab) {
        return tab >= 0 && tab < SEARCHABLE_TAB_COUNT;
    }

    boolean isOpen(int tab) {
        return isSearchableTab(tab) && searchOpen[tab];
    }

    void setOpen(int tab, boolean open) {
        if (isSearchableTab(tab)) {
            searchOpen[tab] = open;
        }
    }

    String getQuery(int tab) {
        return isSearchableTab(tab) ? queries[tab] : "";
    }

    void setQuery(int tab, String query) {
        if (isSearchableTab(tab)) {
            queries[tab] = query == null ? "" : query;
        }
    }

    boolean hasNonBlankQuery(int tab) {
        return !getQuery(tab).trim().isEmpty();
    }

    void close(int tab) {
        if (isSearchableTab(tab)) {
            searchOpen[tab] = false;
            queries[tab] = "";
        }
    }

    interface StringWriter { void put(String key, String value); }
    interface BooleanWriter { void put(String key, boolean value); }
    interface StringReader { String get(String key, String defaultValue); }
    interface BooleanReader { boolean get(String key, boolean defaultValue); }

    void saveTo(Bundle outState, String[] queryKeys, String[] openKeys) {
        if (outState == null) return;
        saveTo(outState::putString, outState::putBoolean, queryKeys, openKeys);
    }

    void saveTo(StringWriter strings, BooleanWriter booleans,
                String[] queryKeys, String[] openKeys) {
        for (int i = 0; i < SEARCHABLE_TAB_COUNT; i++) {
            strings.put(queryKeys[i], queries[i]);
            booleans.put(openKeys[i], searchOpen[i]);
        }
    }

    void restoreFrom(Bundle state, String[] queryKeys, String[] openKeys) {
        if (state == null) return;
        restoreFrom(state::getString, state::getBoolean, queryKeys, openKeys);
    }

    void restoreFrom(StringReader strings, BooleanReader booleans,
                     String[] queryKeys, String[] openKeys) {
        for (int i = 0; i < SEARCHABLE_TAB_COUNT; i++) {
            String q = strings.get(queryKeys[i], "");
            queries[i] = q == null ? "" : q;
            searchOpen[i] = booleans.get(openKeys[i], !queries[i].isEmpty());
        }
    }
}
