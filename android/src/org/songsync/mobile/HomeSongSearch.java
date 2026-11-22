package org.songsync.mobile;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HomeSongSearch implements SongSearchRequests.Listener {
    private final MobileUi ui;
    private final Activity activity;
    private final LinearLayout home;
    private final LinearLayout details;
    private final LinearLayout results;
    private final LinearLayout songs;
    private final EditText input;
    private final Button clear;
    private final Button cancel;
    private final Button retry;
    private final TextView message;
    private final SongSearchRequests requests;
    private final Consumer<OnlineService.SearchResult> pick;
    private boolean active;
    private boolean fromLibrary;
    private String typed = "";

    HomeSongSearch(Activity activity, MobileUi ui, LinearLayout home, LinearLayout details,
            Consumer<OnlineService.SearchResult> pick) {
        this(activity, ui, home, details, () -> false, pick);
    }

    HomeSongSearch(Activity activity, MobileUi ui, LinearLayout home, LinearLayout details,
            BooleanSupplier cleanMode, Consumer<OnlineService.SearchResult> pick) {
        this.activity = activity;
        this.ui = ui;
        this.home = home;
        this.details = details;
        this.pick = pick;
        Handler main = new Handler(Looper.getMainLooper());
        requests = new SongSearchRequests(
            main::post,
            query -> OnlineService.searchTracks(query, cleanMode != null && cleanMode.getAsBoolean()),
            this);
        home.setFocusableInTouchMode(true);

        LinearLayout top = ui.row();
        LinearLayout field = ui.row();
        field.setPaddingRelative(ui.dp(14), 0, ui.dp(4), 0);
        field.setBackground(ui.surface(MobileUi.PANEL, MobileUi.BORDER, 16));
        input = new EditText(activity);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setPaddingRelative(0, ui.dp(8), ui.dp(4), ui.dp(8));
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setHint("Search songs or artists");
        input.setTextSize(16);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(MobileUi.MUTED);
        input.setMinHeight(ui.dp(52));
        input.setCompoundDrawablesRelativeWithIntrinsicBounds(
            new MobileUi.ActionDrawable(MobileUi.Action.SEARCH, ui.dp(19)), null, null, null);
        input.setCompoundDrawablePadding(ui.dp(10));
        field.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        clear = ui.actionButton("Clear search", MobileUi.Action.CLEAR, 16, false, () -> {
            input.setText("");
            focusAndType();
        });
        clear.setBackground(ui.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 24));
        clear.setVisibility(View.GONE);
        field.addView(clear, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        top.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
        cancel = ui.button("Cancel", false, this::handleBack);
        cancel.setContentDescription("Cancel search");
        cancel.setTextColor(MobileUi.ACCENT);
        cancel.setBackground(ui.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 12));
        cancel.setVisibility(View.GONE);
        top.addView(cancel, new LinearLayout.LayoutParams(-2, -2));
        ui.append(home, top, 12);

        results = ui.column();
        results.setVisibility(View.GONE);
        message = ui.caption("", 14, MobileUi.MUTED);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.append(results, message, 4);
        retry = ui.button("Try again", false, () -> submit());
        retry.setVisibility(View.GONE);
        results.addView(retry);
        songs = ui.column();
        ui.append(results, songs, 4);
        ui.append(home, results, 12);

        input.setOnFocusChangeListener((view, focused) -> {
            if (focused && !active) {
                active = true;
                details.setVisibility(View.GONE);
                results.setVisibility(View.VISIBLE);
                cancel.setVisibility(View.VISIBLE);
                idleMessage();
            }
            field.setBackground(ui.surface(MobileUi.PANEL, focused ? MobileUi.ACCENT : MobileUi.BORDER, 16));
        });
        input.setOnTouchListener((view, event) -> {
            // Keep text selection and cursor drags inside the editable field.
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                view.getParent().requestDisallowInterceptTouchEvent(true);
            }
            return false;
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void afterTextChanged(Editable value) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                if (!active) return;
                clear.setVisibility(value.length() == 0 ? View.GONE : View.VISIBLE);
                String query = value.toString().trim();
                if (query.equals(typed)) return;
                typed = query;
                songs.removeAllViews();
                retry.setVisibility(View.GONE);
                idleMessage();
                requests.search(query, false);
            }
        });
        input.setOnEditorActionListener((view, id, event) -> {
            if (event != null) {
                if (event.getKeyCode() != KeyEvent.KEYCODE_ENTER) return false;
                if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0) return true;
            } else if (id != EditorInfo.IME_ACTION_SEARCH && id != EditorInfo.IME_NULL) return false;
            submit();
            return true;
        });
    }

    private void idleMessage() {
        if (typed.isEmpty()) message.setText("Choose a song to download and sync.");
        else if (typed.codePointCount(0, typed.length()) == 1) message.setText("Keep typing or press Search.");
        else message.setText("");
    }

    private InputMethodManager keyboard() {
        return (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
    }

    private void focusAndType() {
        input.requestFocus();
        input.post(() -> {
            if (active && input.hasFocus()) keyboard().showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    void openFromLibrary() {
        if (!input.isEnabled()) return;
        ui.show(MobileUi.Tab.IDENTIFY);
        fromLibrary = true;
        focusAndType();
    }

    private void submit() {
        if (typed.isEmpty()) return;
        keyboard().hideSoftInputFromWindow(input.getWindowToken(), 0);
        requests.search(typed, true);
    }

    @Override public void loading() {
        retry.setVisibility(View.GONE);
        message.setText("Searching…");
    }

    @Override public void failed() {
        message.setText("Couldn’t load songs. Check your connection and try again.");
        retry.setVisibility(View.VISIBLE);
    }

    @Override public void found(List<OnlineService.SearchResult> matches) {
        songs.removeAllViews();
        if (matches.isEmpty()) {
            message.setText("No songs found. Try a different title or artist.");
            return;
        }
        message.setText(matches.size() == 1 ? "1 song · Tap to sync" : matches.size() + " songs · Tap to sync");
        for (OnlineService.SearchResult result : matches) {
            if (songs.getChildCount() > 0) ui.divider(songs, 0);
            addSong(result);
        }
    }

    private void addSong(OnlineService.SearchResult result) {
        String title = result.track.title;
        String artist = result.track.artist;
        String info = artist.isEmpty() || result.album.isEmpty() ? artist + result.album : artist + " · " + result.album;
        String duration = result.durationMs > 0 ? MainActivity.clock(result.durationMs) : "";
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(64));
        row.setPaddingRelative(ui.dp(6), ui.dp(9), ui.dp(6), ui.dp(9));
        row.setBackground(ui.ripple(Color.TRANSPARENT, Color.TRANSPARENT, 12));
        row.setFocusable(true);
        row.setContentDescription("Download and sync " + title + (info.isEmpty() ? "" : ", " + info)
            + (duration.isEmpty() ? "" : ", " + duration));
        row.setOnClickListener(view -> {
            close();
            pick.accept(result);
        });
        LinearLayout labels = ui.column();
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView name = ui.caption(title, 16, Color.WHITE);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(name);
        if (!info.isEmpty()) {
            TextView subtitle = ui.caption(info, 14, MobileUi.MUTED);
            subtitle.setMaxLines(2);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(subtitle);
        }
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        if (!duration.isEmpty()) {
            TextView time = ui.caption(duration, 13, MobileUi.MUTED);
            time.setGravity(Gravity.END);
            time.setPaddingRelative(ui.dp(12), 0, 0, 0);
            time.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(time);
        }
        ui.append(songs, row, 0);
    }

    boolean handleBack() {
        if (!active) return false;
        boolean returnToLibrary = fromLibrary;
        close();
        if (returnToLibrary) ui.show(MobileUi.Tab.LIBRARY);
        return true;
    }

    void close() {
        if (!active) return;
        active = false;
        fromLibrary = false;
        requests.reset();
        keyboard().hideSoftInputFromWindow(input.getWindowToken(), 0);
        home.requestFocus();
        input.setText("");
        typed = "";
        songs.removeAllViews();
        clear.setVisibility(View.GONE);
        retry.setVisibility(View.GONE);
        cancel.setVisibility(View.GONE);
        results.setVisibility(View.GONE);
        details.setVisibility(View.VISIBLE);
    }

    void setEnabled(boolean enabled) {
        if (!enabled) close();
        if (input.isEnabled() != enabled) input.setEnabled(enabled);
    }

    void save(Bundle state) {
        if (active) {
            state.putString("home_search", input.getText().toString());
            state.putBoolean("search_from_library", fromLibrary);
        }
    }

    void restore(String query, boolean library) {
        fromLibrary = library;
        input.requestFocus();
        input.setText(query);
        input.setSelection(input.length());
    }

    void refreshIfActive() {
        if (active && !typed.trim().isEmpty()) {
            requests.reset();
            requests.search(typed, true);
        }
    }

    void destroy() {
        requests.destroy();
    }
}
