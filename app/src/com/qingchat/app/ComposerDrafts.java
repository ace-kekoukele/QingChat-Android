package com.qingchat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;

/** Drafts are local to one account and one conversation. A blank chat has its own slot. */
final class ComposerDrafts implements TextWatcher {
    private final SharedPreferences store;
    private final EditText input;
    private String bound = "";
    private boolean restoring;
    private boolean dirty;
    private final Runnable delayed = this::flush;

    ComposerDrafts(EditText input) {
        this.input = input;
        store = input.getContext().getSharedPreferences("drafts_v1", Context.MODE_PRIVATE);
        input.addTextChangedListener(this);
    }

    private static String key(String account, Models.Conversation chat) {
        if (account == null || account.isEmpty()) return "";
        return account + ":" + (chat == null ? "new" : chat.id);
    }

    void bind(String account, Models.Conversation chat) {
        String next = key(account, chat);
        if (next.equals(bound)) return;
        flush();
        bound = next;
        restore(next.isEmpty() ? "" : store.getString(next, ""));
    }

    private void restore(String value) {
        restoring = true;
        try {
            input.setText(value);
            input.setSelection(input.length());
        } finally {
            restoring = false;
        }
    }

    void clearSent() {
        input.removeCallbacks(delayed);
        dirty = false;
        if (!bound.isEmpty()) store.edit().remove(bound).apply();
        restore("");
    }

    void forget(String account, Models.Conversation chat) {
        String old = key(account, chat);
        if (old.equals(bound)) clearSent();
        else if (!old.isEmpty()) store.edit().remove(old).apply();
    }

    void flush() {
        input.removeCallbacks(delayed);
        if (!dirty || bound.isEmpty()) return;
        String value = input.getText().toString();
        if (value.isEmpty()) store.edit().remove(bound).apply();
        else store.edit().putString(bound, value).apply();
        dirty = false;
    }

    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
    @Override public void afterTextChanged(Editable s) {
        if (restoring || bound.isEmpty()) return;
        dirty = true;
        input.removeCallbacks(delayed);
        input.postDelayed(delayed, 450);
    }
}
