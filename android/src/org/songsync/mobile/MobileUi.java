package org.songsync.mobile;

import android.app.Activity;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;

final class MobileUi {
    static final int BACKGROUND = 0xff100e13;
    static final int PANEL = 0xff1d1920;
    static final int CONTROL = 0xff2b252e;
    static final int BORDER = 0xff3a313c;
    static final int MUTED = 0xffc2b6c4;
    static final int ACCENT = 0xffff718b;
    static final int PRIMARY = 0xffff5474;
    private static final int PRIMARY_TEXT = 0xff210910;
    private static final int TRANSPARENT = Color.TRANSPARENT;
    private static final int PLAYER_TOP = 0xff51243b;
    private static final DecelerateInterpolator EASE_OUT = new DecelerateInterpolator(1.5f);

    enum Tab {
        IDENTIFY("Home"), PLAYER("Player"), LIBRARY("Library");

        final String label;

        Tab(String label) {
            this.label = label;
        }
    }

    enum Action {
        PLAY, PAUSE, STOP, PREV, NEXT, RETRY, IDENTIFY, SEARCH, CLEAR, LYRICS, OUTPUT, TIMING, MORE, FOLDER, SETTINGS, LINK, COLLAPSE
    }

    private static final List<Tab> NAVIGATION_TABS = Arrays.asList(Tab.IDENTIFY, Tab.LIBRARY);

    private final Activity activity;
    private final FrameLayout root;
    private final LinearLayout base;
    private final PlayerLayer playerLayer;
    private final LinearLayout playerSheet;
    private final FrameLayout playerHeader;
    private final Button playerDismiss;
    private final PlayerBackdrop playerBackdrop;
    private ScrollView playerScroll;
    private View playerArtworkArea;
    private View playerTitleArea;
    private final FrameLayout pages;
    private final LinearLayout navigation;
    private final View navigationDivider;
    private TextView homeBrand;
    private TextView homeTitle;
    private boolean compactKeyboard;
    private final EnumMap<Tab, ScrollView> screens = new EnumMap<>(Tab.class);
    private final EnumMap<Tab, LinearLayout> tabs = new EnumMap<>(Tab.class);
    private final MiniBar miniPlayer;
    private final TextView miniTitle;
    private final TextView miniStatus;
    private final LinearLayout miniOpen;
    private final ImageView miniCover;
    private final Button miniSync;
    private Bitmap currentCover;
    private Tab current = Tab.IDENTIFY;
    Runnable onLeaveHome;
    Runnable onMiniDismiss;
    private boolean miniAvailable;
    private boolean playerOpen;
    private boolean visualizerActive;

    MobileUi(Activity activity, Runnable toggleSync) {
        this.activity = activity;
        root = new FrameLayout(activity);
        root.setBackgroundColor(BACKGROUND);
        Window window = activity.getWindow();
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        window.setStatusBarColor(TRANSPARENT);
        window.setNavigationBarColor(TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            window.setNavigationBarContrastEnforced(false);
        }
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout()
                        | android.view.WindowInsets.Type.ime());
                applyInsets(bars.left, bars.top, bars.right, bars.bottom,
                    insets.isVisible(android.view.WindowInsets.Type.ime()));
            } else {
                applyInsets(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom(),
                    insets.getSystemWindowInsetBottom() > insets.getStableInsetBottom() + dp(80));
            }
            return insets;
        });

        base = column();
        root.addView(base, new FrameLayout.LayoutParams(-1, -1));
        pages = new TabSwipeLayer();
        base.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));

        miniPlayer = new MiniBar();
        miniPlayer.setPadding(dp(4), dp(3), dp(6), dp(3));
        miniPlayer.setBackground(surface(0xff282329, BORDER, 16));
        miniOpen = row();
        miniOpen.setPadding(dp(4), dp(4), dp(8), dp(4));
        miniOpen.setBackground(ripple(TRANSPARENT, TRANSPARENT, 14));
        miniOpen.setFocusable(true);
        miniOpen.setOnClickListener(view -> show(Tab.PLAYER));
        FrameLayout thumb = new FrameLayout(activity);
        thumb.setBackground(gradient(12, 0xffe74376, 0xff63235e));
        Icon note = new Icon(Tab.PLAYER, 0xffffffff);
        thumb.addView(note, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        thumb.setClipToOutline(true);
        miniCover = new ImageView(activity);
        miniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        miniCover.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        thumb.addView(miniCover, new FrameLayout.LayoutParams(-1, -1));
        miniOpen.addView(thumb, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout miniLabels = column();
        miniLabels.setPadding(dp(10), 0, dp(8), 0);
        miniTitle = caption("", 14, Color.WHITE);
        miniTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        miniStatus = caption("", 12, MUTED);
        for (TextView line : new TextView[] {miniTitle, miniStatus}) {
            line.setMaxLines(1);
            line.setEllipsize(TextUtils.TruncateAt.END);
            miniLabels.addView(line);
            line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        miniOpen.addView(miniLabels, new LinearLayout.LayoutParams(0, -2, 1));
        miniPlayer.addView(miniOpen, new LinearLayout.LayoutParams(0, -2, 1));
        miniSync = button("Pause sync", false, toggleSync);
        miniSync.setTextSize(12);
        miniSync.setVisibility(View.GONE);
        miniPlayer.addView(miniSync, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams miniParams = new LinearLayout.LayoutParams(-1, -2);
        miniParams.setMargins(dp(16), 0, dp(16), dp(8));
        base.addView(miniPlayer, miniParams);
        miniPlayer.setVisibility(View.GONE);

        navigationDivider = new View(activity);
        navigationDivider.setBackgroundColor(BORDER);
        base.addView(navigationDivider, new LinearLayout.LayoutParams(-1, dp(1)));
        navigation = row();
        navigation.setPadding(dp(8), dp(4), dp(8), dp(4));
        base.addView(navigation, new LinearLayout.LayoutParams(-1, -2));

        playerLayer = new PlayerLayer();
        playerLayer.setClickable(true);
        playerLayer.setVisibility(View.GONE);
        playerBackdrop = new PlayerBackdrop();
        playerBackdrop.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        playerLayer.addView(playerBackdrop, new FrameLayout.LayoutParams(-1, -1));
        playerSheet = column();
        playerHeader = new FrameLayout(activity);
        playerDismiss = actionButton("Minimize Now Playing", Action.COLLAPSE, 22, false, this::dismissPlayer);
        playerDismiss.setBackground(ripple(0xa60f0d12, TRANSPARENT, 24));
        playerHeader.addView(playerDismiss, new FrameLayout.LayoutParams(dp(60), dp(48), Gravity.CENTER));
        playerSheet.addView(playerHeader, new LinearLayout.LayoutParams(-1, dp(56)));
        playerLayer.addView(playerSheet, new FrameLayout.LayoutParams(-1, -1));
        root.addView(playerLayer, new FrameLayout.LayoutParams(-1, -1));
        activity.setContentView(root);
    }

    private void applyInsets(int left, int top, int right, int bottom, boolean keyboard) {
        int height = root.getHeight();
        if (height == 0) height = dp(activity.getResources().getConfiguration().screenHeightDp);
        boolean compact = keyboard && height - top - bottom < dp(400);
        if (compactKeyboard != compact) {
            compactKeyboard = compact;
            int visibility = compact ? View.GONE : View.VISIBLE;
            navigation.setVisibility(visibility);
            navigationDivider.setVisibility(visibility);
            miniPlayer.setVisibility(!compact && miniAvailable ? View.VISIBLE : View.GONE);
            if (homeBrand != null) homeBrand.setVisibility(visibility);
            if (homeTitle != null) homeTitle.setVisibility(visibility);
        }
        base.setPadding(left, top, right, bottom);
        playerSheet.setPadding(left, top, right, bottom);
    }

    LinearLayout screen(Tab tab, String heading) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        FrameLayout center = new FrameLayout(activity);
        scroll.addView(center, new ScrollView.LayoutParams(-1, -2));
        LinearLayout content = column();
        content.setPadding(dp(tab == Tab.PLAYER ? 24 : 20), dp(tab == Tab.PLAYER ? 0 : 18),
            dp(tab == Tab.PLAYER ? 24 : 20), dp(18));
        int width = activity.getResources().getConfiguration().screenWidthDp;
        center.addView(content, new FrameLayout.LayoutParams(width > 620 ? dp(620) : -1, -2,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        if (tab == Tab.PLAYER) {
            playerScroll = scroll;
            playerSheet.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            return content;
        }
        TextView title = caption(heading, 36, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setLetterSpacing(-0.035f);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        if (tab == Tab.IDENTIFY) {
            TextView brand = caption("Song Sync · v21", 15, ACCENT);
            brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            homeBrand = brand;
            homeTitle = title;
            append(content, brand, 0);
            append(content, title, 0);
        } else {
            append(content, title, 2);
        }
        pages.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        screens.put(tab, scroll);

        int tabIndex = NAVIGATION_TABS.indexOf(tab) + 1;
        int tabTotal = NAVIGATION_TABS.size();
        LinearLayout tabView = column();
        tabView.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setSelected(host.isSelected());
                info.setContentDescription(tab.label + ", tab " + tabIndex + " of " + tabTotal);
            }
        });
        tabView.setGravity(Gravity.CENTER);
        tabView.setPadding(0, dp(5), 0, dp(5));
        tabView.setMinimumHeight(dp(52));
        tabView.setFocusable(true);
        tabView.setContentDescription(tab.label + ", tab " + tabIndex + " of " + tabTotal);
        tabView.setOnClickListener(view -> {
            if (current == tab && !playerOpen) {
                if (motionEnabled()) scroll.smoothScrollTo(0, 0);
                else scroll.scrollTo(0, 0);
            } else show(tab);
        });
        Icon icon = new Icon(tab, MUTED);
        tabView.addView(icon, new LinearLayout.LayoutParams(dp(23), dp(23)));
        TextView tabTitle = caption(tab.label, 11, MUTED);
        tabTitle.setGravity(Gravity.CENTER);
        tabTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tabTitle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tabView.addView(tabTitle);
        navigation.addView(tabView, new LinearLayout.LayoutParams(0, -1, 1));
        tabs.put(tab, tabView);
        return content;
    }

    Tab currentTab() {
        return playerOpen ? Tab.PLAYER : current;
    }

    LinearLayout playerFooter() {
        FrameLayout center = new FrameLayout(activity);
        center.setBackground(gradient(0, 0x14100e13, 0x8c100e13));
        LinearLayout footer = column();
        footer.setPadding(dp(20), dp(8), dp(20), dp(7));
        int width = activity.getResources().getConfiguration().screenWidthDp;
        center.addView(footer, new FrameLayout.LayoutParams(width > 620 ? dp(620) : -1, -2,
            Gravity.CENTER_HORIZONTAL));
        playerSheet.addView(center, new LinearLayout.LayoutParams(-1, -2));
        return footer;
    }

    void setPlayerDragAreas(View artwork, View title) {
        playerArtworkArea = artwork;
        playerTitleArea = title;
    }

    void revealPlayerControl(View control) {
        ViewTreeObserver observer = playerLayer.getViewTreeObserver();
        observer.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (observer.isAlive()) observer.removeOnPreDrawListener(this);
                if (playerOpen && control.isShown()) {
                    control.requestRectangleOnScreen(new Rect(0, 0, control.getWidth(), control.getHeight()),
                        !motionEnabled());
                    control.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
                }
                return true;
            }
        });
    }

    void returnToPlayerTop() {
        if (motionEnabled()) playerScroll.smoothScrollTo(0, 0);
        else playerScroll.scrollTo(0, 0);
    }

    Tab navigationTab() {
        return current;
    }

    void show(Tab selected) {
        show(selected, 0);
    }

    private void show(Tab selected, int horizontalDirection) {
        if (current == Tab.IDENTIFY && selected != Tab.IDENTIFY && onLeaveHome != null) onLeaveHome.run();
        if (selected == Tab.PLAYER) {
            presentPlayer();
            return;
        }
        boolean changeTab = current != selected;
        current = selected;
        for (Tab tab : screens.keySet()) {
            boolean active = tab == selected;
            LinearLayout item = tabs.get(tab);
            ScrollView screen = screens.get(tab);
            screen.animate().cancel();
            screen.setAlpha(1f);
            screen.setTranslationX(0f);
            screen.setTranslationY(0f);
            screen.setVisibility(active ? View.VISIBLE : View.GONE);
            if (active && changeTab && !playerOpen) {
                if (horizontalDirection == 0) {
                    enter(screen, 8, 180);
                } else if (motionEnabled()) {
                    screen.setAlpha(0.55f);
                    screen.setTranslationX(dp(28) * horizontalDirection);
                    screen.animate().translationX(0f).alpha(1f)
                        .setInterpolator(EASE_OUT).setDuration(200).start();
                }
            }
            item.setSelected(active);
            item.setBackground(ripple(active ? PANEL : TRANSPARENT, TRANSPARENT, 14));
            int color = active ? ACCENT : MUTED;
            ((Icon) item.getChildAt(0)).setColor(color);
            ((TextView) item.getChildAt(1)).setTextColor(color);
        }
        dismissPlayer();
    }

    private final class TabSwipeLayer extends FrameLayout {
        private final TabSwipeGesture swipe;

        TabSwipeLayer() {
            super(activity);
            swipe = new TabSwipeGesture(ViewConfiguration.get(activity).getScaledTouchSlop());
            setClickable(true);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    swipe.begin(event.getX(), event.getY());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (swipe.move(event.getX(), event.getY())) {
                        cancelPendingInputEvents();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    swipe.cancel();
                    break;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    if (swipe.move(event.getX(), event.getY())) {
                        setPressed(false);
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    int direction = swipe.finish(event.getX(), event.getY(),
                        event.getEventTime() - event.getDownTime(), dp(54), dp(28));
                    if (direction != 0) {
                        int index = NAVIGATION_TABS.indexOf(current);
                        int next = TabSwipeGesture.destination(index, NAVIGATION_TABS.size(), direction,
                            getLayoutDirection() == View.LAYOUT_DIRECTION_RTL);
                        if (index != next) {
                            Tab selected = NAVIGATION_TABS.get(next);
                            show(selected, -direction);
                            announceForAccessibility(selected.label);
                        }
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    swipe.cancel();
                    break;
            }
            return super.onTouchEvent(event);
        }
    }

    void updateMini(boolean available, CharSequence title, CharSequence status) {
        if (miniAvailable == available && TextUtils.equals(miniTitle.getText(), title)
            && TextUtils.equals(miniStatus.getText(), status)) return;
        miniAvailable = available;
        miniTitle.setText(title);
        miniStatus.setText(status);
        miniOpen.setContentDescription("Open Now Playing. " + title + ". " + status);
        boolean appeared = available && !compactKeyboard && miniPlayer.getVisibility() != View.VISIBLE;
        if (available && !compactKeyboard) {
            miniPlayer.animate().cancel();
            miniPlayer.setTranslationX(0f);
            miniPlayer.setAlpha(1f);
            miniPlayer.setVisibility(View.VISIBLE);
        } else {
            miniPlayer.setVisibility(View.GONE);
        }
        if (appeared && !playerOpen) enter(miniPlayer, 10, 180);
    }

    private final class MiniBar extends LinearLayout {
        private final MiniSwipeGesture swipe;

        MiniBar() {
            super(activity);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            swipe = new MiniSwipeGesture(ViewConfiguration.get(activity).getScaledTouchSlop());
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    swipe.begin(event.getRawX(), event.getRawY());
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (swipe.move(event.getRawX(), event.getRawY())) {
                        animate().cancel();
                        cancelPendingInputEvents();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    swipe.end();
                    break;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    boolean wasDragging = swipe.isDragging();
                    if (swipe.move(event.getRawX(), event.getRawY()) || wasDragging) {
                        float dx = swipe.offset(event.getRawX());
                        if (motionEnabled()) {
                            setTranslationX(dx);
                            float span = Math.max(dp(180), getWidth() * 0.7f);
                            setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / span));
                        }
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (swipe.isDragging()) {
                        float dx = swipe.offset(event.getRawX());
                        float threshold = Math.max(dp(72), getWidth() * 0.25f);
                        boolean dismiss = swipe.shouldDismiss(
                            event.getRawX(),
                            event.getEventTime() - event.getDownTime(),
                            threshold,
                            dp(36));
                        swipe.end();
                        if (dismiss) dismissBySwipe(dx >= 0f ? 1 : -1);
                        else snapBack();
                        return true;
                    }
                    swipe.end();
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    if (swipe.isDragging()) {
                        swipe.end();
                        snapBack();
                        return true;
                    }
                    swipe.end();
                    break;
            }
            return super.onTouchEvent(event);
        }

        private void snapBack() {
            if (motionEnabled()) {
                animate().translationX(0f).alpha(1f).setInterpolator(EASE_OUT).setDuration(180).start();
            } else {
                setTranslationX(0f);
                setAlpha(1f);
            }
        }

        private void dismissBySwipe(int direction) {
            Runnable finish = () -> {
                miniAvailable = false;
                setVisibility(View.GONE);
                setTranslationX(0f);
                setAlpha(1f);
                if (onMiniDismiss != null) onMiniDismiss.run();
            };
            if (motionEnabled()) {
                float targetX = direction * Math.max(getWidth(), dp(260));
                animate().translationX(targetX).alpha(0f).setInterpolator(EASE_OUT).setDuration(170)
                    .withEndAction(finish).start();
            } else {
                finish.run();
            }
        }
    }

    void updateMiniSync(boolean enabled, boolean paused) {
        miniSync.setVisibility(enabled ? View.VISIBLE : View.GONE);
        String name = paused ? "Resume sync" : "Pause sync";
        if (!TextUtils.equals(miniSync.getText(), name)) miniSync.setText(name);
    }

    void setNowPlayingCover(Bitmap bitmap) {
        if (currentCover == bitmap) return;
        currentCover = bitmap;
        miniCover.setImageBitmap(bitmap);
        playerBackdrop.setCover(bitmap);
    }

    boolean setVisualizerActive(boolean requested) {
        boolean active = requested && playerOpen && currentCover == null && motionEnabled();
        if (visualizerActive != active) {
            visualizerActive = active;
            if (!active) playerBackdrop.clearVisualizer();
        }
        return active;
    }

    void updateVisualizer(float[] spectrum, float[] wave, float energy) {
        if (visualizerActive) playerBackdrop.updateVisualizer(spectrum, wave, energy);
    }

    void setLyricsShowing(boolean visible) {
        playerBackdrop.setLyricsShowing(visible);
    }

    private static int artworkTone(Bitmap bitmap) {
        int red = 0;
        int green = 0;
        int blue = 0;
        for (int y = 1; y < 7; y++) {
            for (int x = 1; x < 7; x++) {
                int pixel = bitmap.getPixel(bitmap.getWidth() * x / 7, bitmap.getHeight() * y / 7);
                red += Color.red(pixel);
                green += Color.green(pixel);
                blue += Color.blue(pixel);
            }
        }
        return Color.rgb(16 + red / 110, 12 + green / 110, 19 + blue / 110);
    }

    private void presentPlayer() {
        if (playerOpen) return;
        playerOpen = true;
        base.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        playerLayer.setVisibility(View.VISIBLE);
        enter(playerLayer, 96, 300);
        playerLayer.announceForAccessibility("Now Playing");
        playerDismiss.post(() -> {
            if (playerOpen) {
                playerDismiss.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
            }
        });
    }

    void dismissPlayer() {
        if (!playerOpen) return;
        playerOpen = false;
        setVisualizerActive(false);
        playerLayer.animate().cancel();
        if (motionEnabled()) {
            float exitDistance = Math.max(playerLayer.getHeight() * 0.55f, dp(120));
            playerLayer.animate().translationY(Math.max(playerLayer.getTranslationY(), exitDistance))
                .alpha(0f).setInterpolator(EASE_OUT).setDuration(220)
                .withEndAction(this::hidePlayer).start();
        } else {
            hidePlayer();
        }
    }

    private void hidePlayer() {
        playerLayer.setVisibility(View.GONE);
        playerLayer.setTranslationY(0f);
        playerLayer.setAlpha(1f);
        base.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    private final class PlayerLayer extends FrameLayout {
        private final PlayerDragGesture drag;
        private final Rect hitBounds = new Rect();

        PlayerLayer() {
            super(activity);
            drag = new PlayerDragGesture(ViewConfiguration.get(activity).getScaledTouchSlop());
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            if (!playerOpen) return true;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    float x = event.getX();
                    float y = event.getY();
                    boolean overPlayerTop = playerScroll != null && playerScroll.getScrollY() == 0
                        && (contains(playerArtworkArea, x, y, true) || contains(playerTitleArea, x, y, false));
                    drag.begin(event.getRawX(), event.getRawY(),
                        contains(playerHeader, x, y, false) || overPlayerTop);
                    break;
                case MotionEvent.ACTION_MOVE:
                    return dragPlayer(event);
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    cancelDrag();
                    break;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!playerOpen) return true;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    if (dragPlayer(event)) return true;
                    break;
                case MotionEvent.ACTION_UP:
                    if (drag.isDragging()) {
                        boolean close = drag.shouldDismiss(event.getRawY(), dp(56));
                        drag.end();
                        if (close) dismissPlayer();
                        else resetDrag();
                        return true;
                    }
                    drag.end();
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    if (cancelDrag()) return true;
                    break;
            }
            return super.onTouchEvent(event);
        }

        private boolean contains(View view, float x, float y, boolean fullWidth) {
            if (view == null || !view.isShown() || !view.getLocalVisibleRect(hitBounds)) return false;
            offsetDescendantRectToMyCoords(view, hitBounds);
            return y >= hitBounds.top && y < hitBounds.bottom
                && (fullWidth || (x >= hitBounds.left && x < hitBounds.right));
        }

        private boolean dragPlayer(MotionEvent event) {
            boolean alreadyDragging = drag.isDragging();
            if (!drag.move(event.getRawX(), event.getRawY())) return false;
            if (!alreadyDragging) {
                animate().cancel();
                cancelPendingInputEvents();
                setPressed(false);
            }
            if (motionEnabled()) {
                setAlpha(1f);
                setTranslationY(Math.min(getHeight(), drag.offset(event.getRawY())));
            }
            return true;
        }

        private boolean cancelDrag() {
            boolean wasDragging = drag.isDragging();
            drag.end();
            if (wasDragging) resetDrag();
            return wasDragging;
        }
    }

    private void resetDrag() {
        if (!playerOpen) return;
        if (motionEnabled()) {
            playerLayer.animate().translationY(0f).alpha(1f).setInterpolator(EASE_OUT).setDuration(180).start();
        } else {
            playerLayer.setTranslationY(0f);
            playerLayer.setAlpha(1f);
        }
    }

    boolean motionEnabled() {
        return ValueAnimator.areAnimatorsEnabled();
    }

    void enter(View view, int shift, int duration) {
        view.animate().cancel();
        if (!motionEnabled()) {
            view.setAlpha(1f);
            view.setTranslationY(0f);
            return;
        }
        view.setAlpha(0f);
        view.setTranslationY(dp(shift));
        view.animate().alpha(1f).translationY(0f).setInterpolator(EASE_OUT).setDuration(duration).start();
    }

    int dp(int pixels) {
        return Math.round(pixels * activity.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    void append(LinearLayout group, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        group.addView(child, params);
    }

    void actions(LinearLayout group, int gap, View... buttons) {
        addActionRow(group, gap, -2, buttons);
    }

    void playerActions(LinearLayout group, int gap, ActionButton... buttons) {
        addActionRow(group, gap, -1, buttons);
    }

    private void addActionRow(LinearLayout group, int gap, int childHeight, View[] buttons) {
        LinearLayout row = row();
        row.setGravity(Gravity.TOP);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, childHeight, 1);
            if (i > 0) params.setMarginStart(dp(8));
            row.addView(buttons[i], params);
        }
        append(group, row, gap);
    }

    void divider(LinearLayout group, int gap) {
        View divider = new View(activity);
        divider.setBackgroundColor(0x24ffffff);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.topMargin = dp(gap);
        group.addView(divider, params);
    }

    void section(LinearLayout group, String text, int gap) {
        TextView title = caption(text, 19, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        append(group, title, gap);
    }

    LinearLayout panel() {
        LinearLayout layout = column();
        layout.setPadding(dp(15), dp(14), dp(15), dp(14));
        layout.setBackground(surface(PANEL, BORDER, 20));
        return layout;
    }

    LinearLayout homeHero() {
        LinearLayout hero = column();
        hero.setPadding(dp(16), dp(14), dp(16), dp(16));
        hero.setBackground(gradient(24, 0xff522539, 0xff271a2c));
        return hero;
    }

    LinearLayout shortcut(Action icon, String title, String description, Runnable action) {
        LinearLayout tile = new LinearLayout(activity) {
            @Override
            public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(info);
                info.setClassName(Button.class.getName());
            }

            @Override
            public void setEnabled(boolean enabled) {
                if (isEnabled() == enabled) return;
                super.setEnabled(enabled);
                setAlpha(enabled ? 1f : 0.56f);
            }
        };
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setMinimumHeight(dp(64));
        tile.setPadding(dp(12), dp(9), dp(10), dp(9));
        tile.setBackground(ripple(PANEL, BORDER, 18));
        tile.setContentDescription(title + ". " + description);
        tile.setFocusable(true);
        tile.setOnClickListener(view -> action.run());
        ImageView symbol = new ImageView(activity);
        symbol.setImageDrawable(new ActionDrawable(icon, dp(21)));
        symbol.setScaleType(ImageView.ScaleType.CENTER);
        symbol.setBackground(surface(0xff482638, TRANSPARENT, 12));
        tile.addView(symbol, new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout labels = column();
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        labels.setPadding(dp(12), 0, dp(6), 0);
        TextView name = caption(title, 15, Color.WHITE);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        labels.addView(name);
        labels.addView(caption(description, 13, MUTED));
        tile.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = caption("›", 22, MUTED);
        if (activity.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
            arrow.setScaleX(-1f);
        }
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(arrow);
        return tile;
    }

    TextView caption(String text, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1f);
        return view;
    }

    TextField textField(boolean withSearchIcon, String hint, int fillColor) {
        return new TextField(withSearchIcon, hint, fillColor);
    }

    final class TextField {
        final LinearLayout box;
        final EditText input;
        final Button clear;
        private final ActionDrawable searchIcon;
        private final int fillColor;
        Consumer<Boolean> onFocusChange;

        TextField(boolean withSearchIcon, String hint, int fillColor) {
            this.fillColor = fillColor;
            box = row();
            box.setPaddingRelative(dp(withSearchIcon ? 14 : 16), 0, dp(4), 0);
            box.setBackground(fieldSurface(fillColor, BORDER, 16, 1f));
            box.setFocusable(true);
            box.setClickable(true);

            if (withSearchIcon) {
                searchIcon = new ActionDrawable(Action.SEARCH, dp(18));
                searchIcon.setColor(MUTED);
                ImageView iconView = new ImageView(activity);
                iconView.setImageDrawable(searchIcon);
                iconView.setScaleType(ImageView.ScaleType.CENTER);
                iconView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(20), dp(20));
                iconLp.setMarginEnd(dp(10));
                box.addView(iconView, iconLp);
            } else {
                searchIcon = null;
            }

            input = new EditText(activity);
            input.setBackground(null);
            input.setGravity(Gravity.CENTER_VERTICAL);
            input.setPaddingRelative(0, dp(10), dp(4), dp(10));
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setSingleLine(true);
            input.setImeOptions((withSearchIcon ? EditorInfo.IME_ACTION_SEARCH : EditorInfo.IME_ACTION_DONE)
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            input.setHint(hint);
            input.setTextSize(15);
            input.setTextColor(Color.WHITE);
            input.setHintTextColor(0xff9d90a1);
            input.setHighlightColor(0x4dff718b);
            input.setMinHeight(dp(48));
            if (Build.VERSION.SDK_INT >= 29) {
                GradientDrawable cursor = new GradientDrawable();
                cursor.setSize(dp(2), dp(20));
                cursor.setColor(ACCENT);
                input.setTextCursorDrawable(cursor);
            }
            box.addView(input, new LinearLayout.LayoutParams(0, -2, 1));

            clear = actionButton("Clear text", Action.CLEAR, 14, false, () -> {
                input.setText("");
                focusAndShowKeyboard();
            });
            clear.setBackground(ripple(TRANSPARENT, TRANSPARENT, 20));
            clear.setVisibility(View.GONE);
            box.addView(clear, new LinearLayout.LayoutParams(dp(40), dp(40)));

            box.setOnClickListener(view -> focusAndShowKeyboard());
            input.setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    view.getParent().requestDisallowInterceptTouchEvent(true);
                }
                return false;
            });
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    clear.setVisibility(s == null || s.length() == 0 ? View.GONE : View.VISIBLE);
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            input.setOnFocusChangeListener((view, focused) -> {
                box.setBackground(fieldSurface(
                    TextField.this.fillColor,
                    focused ? ACCENT : BORDER,
                    16,
                    focused ? 1.5f : 1f));
                if (searchIcon != null) {
                    searchIcon.setColor(focused ? ACCENT : MUTED);
                    box.invalidate();
                }
                if (onFocusChange != null) onFocusChange.accept(focused);
            });
        }

        void focusAndShowKeyboard() {
            input.requestFocus();
            input.post(() -> {
                if (!input.hasFocus()) return;
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            });
        }

        void setEnabled(boolean enabled) {
            input.setEnabled(enabled);
            clear.setEnabled(enabled);
            box.setAlpha(enabled ? 1f : 0.56f);
        }
    }

    private GradientDrawable fieldSurface(int fill, int stroke, int radius, float strokeDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        int width = Math.max(1, Math.round(strokeDp * activity.getResources().getDisplayMetrics().density));
        if (stroke != TRANSPARENT) shape.setStroke(width, stroke);
        return shape;
    }

    Button button(String text, boolean primary, Runnable action) {
        Button button = new Button(activity);
        button.setAllCaps(false);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextSize(14);
        button.setTextColor(new ColorStateList(
            new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
            new int[] {0xffa094a2, primary ? PRIMARY_TEXT : Color.WHITE}));
        button.setText(text);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(8), dp(9), dp(8), dp(9));
        button.setGravity(Gravity.CENTER);
        button.setStateListAnimator(null);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[] {-android.R.attr.state_enabled}, surface(PANEL, BORDER, 14));
        background.addState(new int[0], ripple(primary ? PRIMARY : CONTROL, TRANSPARENT, 14));
        button.setBackground(background);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    Switch toggleSwitch(String text, boolean checked, Consumer<Boolean> onToggle) {
        Switch toggle = new Switch(activity);
        toggle.setAllCaps(false);
        toggle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        toggle.setTextSize(14);
        toggle.setTextColor(Color.WHITE);
        toggle.setText(text);
        toggle.setChecked(checked);
        toggle.setMinHeight(dp(48));
        toggle.setMinimumHeight(dp(48));
        toggle.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        toggle.setPaddingRelative(dp(12), dp(9), dp(12), dp(9));
        toggle.setBackground(ripple(CONTROL, TRANSPARENT, 14));
        toggle.setThumbTintList(new ColorStateList(
            new int[][] {new int[] {android.R.attr.state_checked}, new int[0]},
            new int[] {ACCENT, MUTED}));
        toggle.setTrackTintList(new ColorStateList(
            new int[][] {new int[] {android.R.attr.state_checked}, new int[0]},
            new int[] {0x66ff718b, BORDER}));
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> onToggle.accept(isChecked));
        return toggle;
    }

    void announceStatus(CharSequence text) {
        if (text != null && text.length() > 0) {
            root.announceForAccessibility(text);
        }
    }

    ActionButton actionButton(String label, Action glyph, int iconSize, boolean showLabel, Runnable action) {
        return new ActionButton(label, glyph, iconSize, showLabel, action);
    }

    void stylePlayerButton(ActionButton button, boolean mainAction, boolean toolbar) {
        button.setMinHeight(dp(toolbar ? 52 : 58));
        button.setMinimumHeight(dp(toolbar ? 52 : 58));
        button.setTextSize(toolbar ? 12 : 14);
        button.setTypeface(Typeface.DEFAULT, toolbar ? Typeface.NORMAL : Typeface.BOLD);
        button.setPadding(dp(8), dp(6), dp(8), dp(6));
        StateListDrawable background = new StateListDrawable();
        if (toolbar) {
            background.addState(new int[] {android.R.attr.state_selected}, ripple(0x33ff9db6, TRANSPARENT, 14));
            background.addState(new int[0], ripple(TRANSPARENT, TRANSPARENT, 14));
        } else {
            background.addState(new int[0], ripple(mainAction ? 0xff913e5a : 0x22ffffff, TRANSPARENT, 20));
        }
        button.setBackground(background);
    }

    final class ActionButton extends Button {
        private final int iconSize;
        private final boolean showLabel;
        private Action glyph;
        private ActionDrawable centeredIcon;

        ActionButton(String label, Action glyph, int iconSize, boolean showLabel, Runnable action) {
            super(activity);
            this.iconSize = iconSize;
            this.showLabel = showLabel;
            setAllCaps(false);
            setTextSize(12);
            setTextColor(Color.WHITE);
            setMinWidth(dp(48));
            setMinimumWidth(dp(48));
            setMinHeight(dp(48));
            setMinimumHeight(dp(48));
            setPadding(dp(4), dp(7), dp(4), dp(7));
            setGravity(Gravity.CENTER);
            setCompoundDrawablePadding(dp(4));
            setStateListAnimator(null);
            setBackground(ripple(showLabel ? TRANSPARENT : 0x492e2630, TRANSPARENT, 26));
            setOnClickListener(view -> action.run());
            setAction(label, glyph);
        }

        void setAction(String label, Action icon) {
            if (glyph != icon) {
                glyph = icon;
                ActionDrawable drawable = new ActionDrawable(icon, dp(iconSize));
                if (showLabel) {
                    setCompoundDrawablesWithIntrinsicBounds(null, drawable, null, null);
                } else {
                    centeredIcon = drawable;
                    invalidate();
                }
            }
            if (showLabel && !TextUtils.equals(getText(), label)) setText(label);
            if (!TextUtils.equals(getContentDescription(), label)) setContentDescription(label);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (centeredIcon == null) return;
            int size = dp(iconSize);
            int left = (getWidth() - size) / 2;
            int top = (getHeight() - size) / 2;
            centeredIcon.setBounds(left, top, left + size, top + size);
            centeredIcon.draw(canvas);
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setAlpha(enabled ? 1f : 0.42f);
        }
    }

    static final class ActionDrawable extends Drawable {
        private final Action action;
        private final int size;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        ActionDrawable(Action action, int size) {
            this.action = action;
            this.size = size;
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(1.75f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        void setColor(int color) { paint.setColor(color); }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            canvas.save();
            canvas.translate(bounds.left, bounds.top);
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
            paint.setStyle(Paint.Style.STROKE);
            switch (action) {
                case PLAY:
                    paint.setStyle(Paint.Style.FILL);
                    shape(canvas, 6, 3, 21, 12, 6, 21, true);
                    break;
                case PAUSE:
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawRoundRect(6, 4, 10, 20, 1.5f, 1.5f, paint);
                    canvas.drawRoundRect(14, 4, 18, 20, 1.5f, 1.5f, paint);
                    break;
                case STOP:
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawRoundRect(5, 5, 19, 19, 2, 2, paint);
                    break;
                case PREV:
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawRoundRect(5, 5, 7.5f, 19, 1f, 1f, paint);
                    shape(canvas, 19, 5, 9, 12, 19, 19, true);
                    break;
                case NEXT:
                    paint.setStyle(Paint.Style.FILL);
                    shape(canvas, 5, 5, 15, 12, 5, 19, true);
                    canvas.drawRoundRect(16.5f, 5, 19, 19, 1f, 1f, paint);
                    break;
                case RETRY:
                    canvas.drawArc(5, 5, 19, 19, 45, 270, false, paint);
                    shape(canvas, 15.5f, 3.5f, 19.5f, 7.5f, 14.5f, 9f, false);
                    break;
                case IDENTIFY:
                    canvas.drawLine(4, 10, 4, 14, paint);
                    canvas.drawLine(8, 7, 8, 17, paint);
                    canvas.drawLine(12, 4, 12, 20, paint);
                    canvas.drawLine(16, 7, 16, 17, paint);
                    canvas.drawLine(20, 10, 20, 14, paint);
                    break;
                case SEARCH:
                    canvas.drawCircle(10.5f, 10.5f, 6.2f, paint);
                    canvas.drawLine(15.2f, 15.2f, 20.5f, 20.5f, paint);
                    break;
                case CLEAR:
                    canvas.drawLine(6, 6, 18, 18, paint);
                    canvas.drawLine(18, 6, 6, 18, paint);
                    break;
                case LYRICS:
                    canvas.drawRoundRect(3, 4, 21, 18, 3, 3, paint);
                    shape(canvas, 7, 18, 7, 22, 12, 18, false);
                    canvas.drawLine(7, 9, 10, 9, paint);
                    canvas.drawLine(7, 13, 15, 13, paint);
                    break;
                case OUTPUT:
                    canvas.drawArc(4, 3, 20, 21, 183, 174, false, paint);
                    canvas.drawRoundRect(3, 11, 8, 19, 2, 2, paint);
                    canvas.drawRoundRect(16, 11, 21, 19, 2, 2, paint);
                    break;
                case TIMING:
                    for (int i = 5; i <= 19; i += 7) {
                        canvas.drawLine(4, i, 20, i, paint);
                        canvas.drawCircle(i == 12 ? 8 : 15, i, 2, paint);
                    }
                    break;
                case MORE:
                    paint.setStyle(Paint.Style.FILL);
                    for (int i = 5; i <= 19; i += 7) canvas.drawCircle(12, i, 1.8f, paint);
                    break;
                case FOLDER:
                    path.reset();
                    path.moveTo(3, 17);
                    path.lineTo(3, 6);
                    path.lineTo(9, 6);
                    path.lineTo(11, 8);
                    path.lineTo(21, 8);
                    path.lineTo(21, 18);
                    path.lineTo(3, 18);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                case SETTINGS:
                    canvas.drawCircle(12, 12, 3.1f, paint);
                    canvas.drawCircle(12, 12, 6.2f, paint);
                    for (int i = 0; i < 8; i++) {
                        double a = i * (Math.PI / 4.0);
                        float c = (float) Math.cos(a);
                        float s = (float) Math.sin(a);
                        canvas.drawLine(12f + c * 6.4f, 12f + s * 6.4f, 12f + c * 9.0f, 12f + s * 9.0f, paint);
                    }
                    break;
                case LINK:
                    canvas.rotate(-40f, 12f, 12f);
                    canvas.drawRoundRect(2, 8, 11, 16, 4, 4, paint);
                    canvas.drawRoundRect(13, 8, 22, 16, 4, 4, paint);
                    canvas.drawLine(8, 12, 16, 12, paint);
                    break;
                case COLLAPSE:
                    shape(canvas, 5, 9, 12, 15, 19, 9, false);
                    break;
            }
            canvas.restore();
        }

        private void shape(Canvas canvas, float x, float y, float x2, float y2, float x3, float y3, boolean close) {
            path.reset();
            path.moveTo(x, y);
            path.lineTo(x2, y2);
            path.lineTo(x3, y3);
            if (close) path.close();
            canvas.drawPath(path, paint);
        }
    }

    private final class PlayerBackdrop extends View {
        private static final int VIZ_BARS = 28;
        private static final int VIZ_WAVE_POINTS = 64;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint vizPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect source = new Rect();
        private final Rect target = new Rect();
        private final Rect blurSource = new Rect();
        private final Rect blurTarget = new Rect();
        private final Path artClip = new Path();
        private final RectF artRect = new RectF();
        private final RectF barRect = new RectF();
        private final Path wavePath = new Path();
        private final Path haloWavePath = new Path();
        private final float[] spectrum = new float[VIZ_BARS];
        private final float[] wave = new float[VIZ_WAVE_POINTS];
        private float energy;
        private float phase;
        private Bitmap cover;
        private Bitmap blurredCover;
        private int tone = PLAYER_TOP;
        private LinearGradient fade;
        private int lyricsShade;
        private ValueAnimator shadeChange;

        PlayerBackdrop() {
            super(activity);
        }

        void updateVisualizer(float[] nextSpectrum, float[] nextWave, float nextEnergy) {
            float targetEnergy = Math.max(0f, Math.min(1f, nextEnergy));
            float energyRate = targetEnergy > energy ? 0.45f : 0.18f;
            energy += (targetEnergy - energy) * energyRate;
            phase = (phase + 0.14f + energy * 0.22f) % 628.3185f;
            if (nextSpectrum != null) {
                int len = Math.min(VIZ_BARS, nextSpectrum.length);
                for (int i = 0; i < len; i++) {
                    float target = Math.max(0f, Math.min(1f, nextSpectrum[i]));
                    float rate = target > spectrum[i] ? 0.50f : 0.22f;
                    spectrum[i] += (target - spectrum[i]) * rate;
                }
            }
            if (nextWave != null) {
                int len = Math.min(VIZ_WAVE_POINTS, nextWave.length);
                for (int i = 0; i < len; i++) {
                    float target = Math.max(-1f, Math.min(1f, nextWave[i]));
                    wave[i] += (target - wave[i]) * 0.52f;
                }
            }
            if (cover == null) invalidate();
        }

        void setCover(Bitmap cover) {
            this.cover = cover;
            this.blurredCover = makeBlurredBackdrop(cover);
            tone = cover == null ? PLAYER_TOP : artworkTone(cover);
            updateBounds(getWidth(), getHeight());
            invalidate();
        }

        private Bitmap makeBlurredBackdrop(Bitmap src) {
            if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) return null;
            try {
                int maxDim = Math.max(src.getWidth(), src.getHeight());
                int w = Math.max(8, Math.min(24, Math.round(24f * src.getWidth() / maxDim)));
                int h = Math.max(8, Math.min(24, Math.round(24f * src.getHeight() / maxDim)));
                Bitmap small = Bitmap.createScaledBitmap(src, w, h, true);
                Bitmap softer = Bitmap.createScaledBitmap(small, Math.max(6, w / 2), Math.max(6, h / 2), true);
                if (softer != small) {
                    Bitmap smooth = Bitmap.createScaledBitmap(softer, w, h, true);
                    if (softer != src) softer.recycle();
                    if (small != src && small != smooth) small.recycle();
                    return smooth;
                }
                return small;
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        void clearVisualizer() {
            Arrays.fill(spectrum, 0f);
            Arrays.fill(wave, 0f);
            energy = 0f;
            phase = 0f;
            if (cover == null) invalidate();
        }

        void setLyricsShowing(boolean visible) {
            if (shadeChange != null) shadeChange.cancel();
            int end = visible ? 226 : 0;
            if (!motionEnabled() || getVisibility() != View.VISIBLE) {
                lyricsShade = end;
                invalidate();
                return;
            }
            shadeChange = ValueAnimator.ofInt(lyricsShade, end);
            shadeChange.setDuration(210);
            shadeChange.setInterpolator(EASE_OUT);
            shadeChange.addUpdateListener(animation -> {
                lyricsShade = (int) animation.getAnimatedValue();
                invalidate();
            });
            shadeChange.start();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (shadeChange != null) shadeChange.cancel();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            updateBounds(width, height);
        }

        private void updateBounds(int width, int height) {
            if (width == 0 || height == 0) return;
            int imageHeight = Math.max(1, (int) (height * 0.65f));
            int bottom = Color.rgb(Color.red(tone) * 3 / 4, Color.green(tone) * 3 / 4, Color.blue(tone) * 3 / 4);
            fade = new LinearGradient(0, 0, 0, height,
                new int[] {0x880f0c12, 0x220f0c12, 0x550f0c12, tone, bottom},
                new float[] {0f, 0.13f, 0.33f, 0.64f, 1f}, Shader.TileMode.CLAMP);
            blurTarget.set(0, 0, width, imageHeight);
            target.setEmpty();
            artClip.reset();
            if (cover == null) return;
            if (blurredCover != null && blurredCover.getWidth() > 0 && blurredCover.getHeight() > 0) {
                float bgScale = Math.max(
                    width / (float) blurredCover.getWidth(),
                    imageHeight / (float) blurredCover.getHeight());
                int cropW = Math.max(1, Math.min(blurredCover.getWidth(), Math.round(width / bgScale)));
                int cropH = Math.max(1, Math.min(blurredCover.getHeight(), Math.round(imageHeight / bgScale)));
                int bgLeft = (blurredCover.getWidth() - cropW) / 2;
                int bgTop = (blurredCover.getHeight() - cropH) / 2;
                blurSource.set(bgLeft, bgTop, bgLeft + cropW, bgTop + cropH);
            }
            int topPad = Math.min(dp(64), imageHeight / 4);
            int availW = Math.max(dp(96), width - dp(48));
            int availH = Math.max(dp(96), imageHeight - topPad - dp(14));
            int squareSide = Math.max(1, Math.min(availW, availH));
            float fgScale = Math.min(squareSide / (float) cover.getWidth(), squareSide / (float) cover.getHeight());
            int drawW = Math.max(1, Math.round(cover.getWidth() * fgScale));
            int drawH = Math.max(1, Math.round(cover.getHeight() * fgScale));
            int fgLeft = Math.round((width - drawW) * 0.5f);
            int fgTop = topPad + Math.round((availH - drawH) * 0.5f);
            source.set(0, 0, cover.getWidth(), cover.getHeight());
            target.set(fgLeft, fgTop, fgLeft + drawW, fgTop + drawH);
            artRect.set(target);
            artClip.addRoundRect(artRect, dp(14), dp(14), Path.Direction.CW);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawColor(tone);
            if (cover != null && blurredCover != null && !blurSource.isEmpty()) {
                paint.setAlpha(135);
                canvas.drawBitmap(blurredCover, blurSource, blurTarget, paint);
                paint.setAlpha(255);
            } else if (cover == null && lyricsShade == 0) {
                drawAudioVisualizer(canvas, getWidth(), getHeight());
            }
            paint.setShader(fade);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setShader(null);
            paint.setColor(Color.WHITE);
            if (cover != null && !target.isEmpty() && lyricsShade < 220) {
                int save = canvas.save();
                canvas.clipPath(artClip);
                canvas.drawBitmap(cover, source, target, paint);
                canvas.restoreToCount(save);
            }
            if (lyricsShade > 0) canvas.drawColor(Color.argb(lyricsShade, 16, 13, 19));
        }

        private void drawAudioVisualizer(Canvas canvas, int w, int h) {
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h * 0.265f;
            float baseRadius = Math.min(w, h) / 10.5f;

            // Soft sound-reactive concentric ambient halos
            vizPaint.setStyle(Paint.Style.STROKE);
            vizPaint.setStrokeWidth(dp(1));
            float pulseScale = 1f + energy * 0.16f;
            for (int i = 1; i <= 4; i++) {
                int alpha = Math.max(12, Math.min(68, Math.round((20f + energy * 34f) * (5 - i) / 4f)));
                vizPaint.setColor(Color.argb(alpha, 255, 196, 214));
                canvas.drawCircle(cx, cy, baseRadius * i * pulseScale, vizPaint);
            }

            // Symmetric spectrum equalizer bars
            float sidePad = dp(24);
            float stageW = Math.max(dp(40), w - sidePad * 2f);
            float slotW = stageW / VIZ_BARS;
            float barW = Math.max(dp(3), slotW * 0.54f);
            float maxHalfBar = h * 0.145f;
            vizPaint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < VIZ_BARS; i++) {
                float mag = spectrum[i];
                float idle = 0.045f + 0.025f * (float) Math.sin(phase * 0.7f + i * 0.35f);
                float level = Math.max(idle, mag);
                float halfH = dp(4) + level * maxHalfBar;
                float x0 = sidePad + i * slotW + (slotW - barW) * 0.5f;
                int barAlpha = Math.max(60, Math.min(220, Math.round(72 + level * 145)));
                vizPaint.setColor(i % 2 == 0
                    ? Color.argb(barAlpha, 255, 92, 128)
                    : Color.argb(barAlpha, 255, 148, 174));
                barRect.set(x0, cy - halfH, x0 + barW, cy + halfH);
                canvas.drawRoundRect(barRect, barW * 0.5f, barW * 0.5f, vizPaint);
            }

            // Live continuous sound waveform + soft harmonic halo wave
            wavePath.reset();
            haloWavePath.reset();
            float waveAmp = h * (0.045f + energy * 0.11f);
            float haloAmp = waveAmp * 1.28f;
            for (int i = 0; i < VIZ_WAVE_POINTS; i++) {
                float u = i / (float) (VIZ_WAVE_POINTS - 1);
                float env = (float) Math.sin(u * Math.PI);
                float x = sidePad * 0.5f + (w - sidePad) * u;
                float sample = wave[i];
                float ripple = (float) Math.sin(u * 12.566f - phase * 1.4f) * (0.08f + energy * 0.22f);
                float y = cy + (sample + ripple) * waveAmp * env;
                float hy = cy + (-sample * 0.75f + (float) Math.cos(u * 9.42f + phase) * (0.10f + energy * 0.18f))
                    * haloAmp * env;
                if (i == 0) {
                    wavePath.moveTo(x, y);
                    haloWavePath.moveTo(x, hy);
                } else {
                    wavePath.lineTo(x, y);
                    haloWavePath.lineTo(x, hy);
                }
            }
            vizPaint.setStyle(Paint.Style.STROKE);
            vizPaint.setStrokeCap(Paint.Cap.ROUND);
            vizPaint.setStrokeJoin(Paint.Join.ROUND);
            vizPaint.setStrokeWidth(dp(4));
            vizPaint.setColor(Color.argb(Math.min(130, Math.round(44 + energy * 75)), 255, 113, 139));
            canvas.drawPath(haloWavePath, vizPaint);

            vizPaint.setStrokeWidth(dp(2));
            vizPaint.setColor(Color.argb(Math.min(245, Math.round(145 + energy * 100)), 255, 224, 234));
            canvas.drawPath(wavePath, vizPaint);
            vizPaint.setStyle(Paint.Style.FILL);
        }
    }

    GradientDrawable surface(int fill, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != TRANSPARENT) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private GradientDrawable gradient(int radius, int from, int to) {
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {from, to});
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    RippleDrawable ripple(int fill, int stroke, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x32ffffff), surface(fill, stroke, radius),
            surface(Color.WHITE, TRANSPARENT, radius));
    }

    final class Artwork extends FrameLayout {
        private final Signal signal;

        Artwork() {
            super(activity);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            signal = new Signal();
            addView(signal, new FrameLayout.LayoutParams(-1, -1));
        }

        void setActive(boolean active) {
            signal.setActive(active);
        }
    }

    private final class Signal extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator pulse;
        private boolean active;
        private float pulseFraction;

        Signal() {
            super(activity);
        }

        void setActive(boolean active) {
            if (this.active == active) return;
            this.active = active;
            refreshPulse();
        }

        @Override
        public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            refreshPulse();
        }

        @Override
        protected void onDetachedFromWindow() {
            stopPulse();
            super.onDetachedFromWindow();
        }

        private void refreshPulse() {
            if (!active || !isShown() || !isAttachedToWindow() || !motionEnabled()) {
                stopPulse();
                return;
            }
            if (pulse != null) return;
            pulse = ValueAnimator.ofFloat(0f, 1f);
            pulse.setDuration(1150);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.REVERSE);
            pulse.setInterpolator(EASE_OUT);
            pulse.addUpdateListener(animation -> {
                pulseFraction = (float) animation.getAnimatedValue();
                invalidate();
            });
            pulse.start();
        }

        private void stopPulse() {
            if (pulse == null) return;
            pulse.cancel();
            pulse = null;
            pulseFraction = 0f;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float unit = Math.min(getWidth(), getHeight()) / 140f;
            canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(unit, unit);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(0x44ffd6e6);
            for (int radius = 31; radius <= 67; radius += 12) {
                canvas.drawCircle(0, 0, radius + (radius - 31) * pulseFraction / 12f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(PRIMARY);
            canvas.drawCircle(0, 0, 30, paint);
            paint.setColor(PRIMARY_TEXT);
            paint.setStrokeWidth(3.5f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(-12, -4, -12, 4, paint);
            canvas.drawLine(-6, -10, -6, 10, paint);
            canvas.drawLine(0, -16, 0, 16, paint);
            canvas.drawLine(6, -10, 6, 10, paint);
            canvas.drawLine(12, -4, 12, 4, paint);
            canvas.restore();
        }
    }

    private final class Icon extends View {
        private final Tab tab;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Icon(Tab tab, int color) {
            super(activity);
            this.tab = tab;
            paint.setColor(color);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.save();
            canvas.scale(getWidth() / 24f, getHeight() / 24f);
            paint.setStyle(Paint.Style.STROKE);
            switch (tab) {
                case IDENTIFY:
                    canvas.drawLine(4, 10, 4, 14, paint);
                    canvas.drawLine(8, 7, 8, 17, paint);
                    canvas.drawLine(12, 4, 12, 20, paint);
                    canvas.drawLine(16, 7, 16, 17, paint);
                    canvas.drawLine(20, 10, 20, 14, paint);
                    break;
                case PLAYER:
                    canvas.drawLine(11, 17, 11, 5, paint);
                    canvas.drawLine(11, 5, 19, 3, paint);
                    canvas.drawLine(19, 3, 19, 14, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawOval(5, 14, 12, 20, paint);
                    canvas.drawOval(13, 11, 20, 17, paint);
                    break;
                case LIBRARY:
                    canvas.drawRoundRect(4, 5, 7, 19, 1, 1, paint);
                    canvas.drawRoundRect(10, 5, 13, 19, 1, 1, paint);
                    canvas.save();
                    canvas.rotate(-15, 17, 12);
                    canvas.drawRoundRect(16, 5, 19, 19, 1, 1, paint);
                    canvas.restore();
                    break;
            }
            canvas.restore();
        }
    }
}
