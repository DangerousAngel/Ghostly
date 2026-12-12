package da.ghostly.com;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.util.Locale;

/**
 * DesktopCursorController
 *
 * Manages the "Desktop Version" virtual cursor overlay, floating control bar
 * (trackpad + Left Click / Right Click buttons), DOM hit-testing via
 * document.elementFromPoint, and custom in-app context menu fallback.
 *
 * Browser & Security Constraints Handled:
 * 1. Synthetic PointerEvent/MouseEvent calls dispatched via JavaScript have
 *    isTrusted === false, so they cannot force the browser/OS to open a
 *    native system context menu or perform privileged actions. When a page's
 *    contextmenu handler does not call preventDefault(), this controller opens
 *    Ghostly's in-app context menu anchored near the virtual cursor.
 * 2. Cross-origin iframes block DOM inspection and synthetic event dispatch
 *    due to the Same-Origin Policy (SecurityError / null contentDocument).
 *    Left Click still reaches cross-origin iframes via trusted native Android
 *    MotionEvent dispatch on the WebView; Right Click detects the cross-origin
 *    boundary and opens the in-app fallback menu with a clear restriction note.
 * 3. When JavaScript is blocked in Ghostly Settings, evaluateJavascript does
 *    not run; Left Click continues working natively via MotionEvent, and Right
 *    Click falls back directly to WebView.HitTestResult + page actions.
 */
public class DesktopCursorController {

    public interface HostCallback {
        GhostWebView getActiveWebView();
        View getActiveContentView();
        boolean isJavaScriptEnabled();
        void onOpenUrlInNewTab(String url);
        void onOpenUrlInCurrentTab(String url);
        void onCopyText(String text, String toastMessage);
        void onShareUrl(String url);
        void onDownloadUrl(String url);
        void onNavigateBack();
        void onNavigateForward();
        void onReloadPage();
        void onOpenFindInPage();
        void onDisableDesktopModeRequested();
        void onFocusWebViewRequested();
    }

    private static final int INVALID_POINTER_ID = -1;
    private static final float TRACKPAD_SENSITIVITY = 1.45f;
    private static final long LEFT_CLICK_TAP_DURATION_MS = 24L;
    private static final long HOVER_THROTTLE_MS = 65L;

    private final Context context;
    private final HostCallback hostCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final float density;

    // Overlay views
    private final FrameLayout overlayRoot;
    private final VirtualCursorView cursorView;
    private final View cursorPulseRing;
    private final LinearLayout floatingControlBar;
    private final View barDragHandle;
    private final TextView tvCursorCoords;
    private final TextView btnCollapseCursorBar;
    private final ImageButton btnCloseDesktopCursor;
    private final View trackpadArea;
    private final Button btnLeftClick;
    private final Button btnRightClick;

    // In-app fallback context menu views
    private final FrameLayout contextMenuScrim;
    private final LinearLayout contextMenuCard;
    private final TextView tvContextMenuHeader;
    private final TextView tvContextMenuSubtitle;
    private final ScrollView contextMenuScroll;
    private final LinearLayout contextMenuItemsContainer;

    // State
    private boolean enabled = false;
    private boolean barCollapsed = false;
    private boolean hasInitialLayout = false;

    private float cursorX = 0f;
    private float cursorY = 0f;
    private float barX = 0f;
    private float barY = 0f;
    private int lastWidth = 0;
    private int lastHeight = 0;

    private float cursorHotspotOffsetPx;
    private float edgeMarginPx;
    private String currentHoverLabel = "";
    private long lastHoverDispatchMs = 0L;
    private boolean hoverPending = false;

    // Touch tracking
    private int trackpadPointerId = INVALID_POINTER_ID;
    private float lastTrackpadX = 0f;
    private float lastTrackpadY = 0f;

    private int barDragPointerId = INVALID_POINTER_ID;
    private float lastBarRawX = 0f;
    private float lastBarRawY = 0f;

    private GhostWebView observedScrollWebView;
    private final View.OnLayoutChangeListener overlayLayoutListener;
    private final Runnable hoverRunnable = this::dispatchHoverUpdate;

    public DesktopCursorController(Context context, View overlayContainer, HostCallback hostCallback) {
        this.context = context;
        this.hostCallback = hostCallback;

        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        this.density = dm.density;
        // Tip of ic_desktop_cursor is at (2, 2) inside a 24x24 viewport rendered at 26dp
        this.cursorHotspotOffsetPx = (2f / 24f) * (26f * density);
        this.edgeMarginPx = 10f * density;

        this.overlayRoot = overlayContainer.findViewById(R.id.desktopOverlayRoot);
        this.cursorView = overlayContainer.findViewById(R.id.virtualCursorView);
        this.cursorPulseRing = overlayContainer.findViewById(R.id.cursorPulseRing);
        this.floatingControlBar = overlayContainer.findViewById(R.id.floatingControlBar);
        this.barDragHandle = overlayContainer.findViewById(R.id.cursorBarDragHandle);
        this.tvCursorCoords = overlayContainer.findViewById(R.id.tvCursorCoords);
        this.btnCollapseCursorBar = overlayContainer.findViewById(R.id.btnCollapseCursorBar);
        this.btnCloseDesktopCursor = overlayContainer.findViewById(R.id.btnCloseDesktopCursor);
        this.trackpadArea = overlayContainer.findViewById(R.id.trackpadArea);
        this.btnLeftClick = overlayContainer.findViewById(R.id.btnLeftClick);
        this.btnRightClick = overlayContainer.findViewById(R.id.btnRightClick);

        this.contextMenuScrim = overlayContainer.findViewById(R.id.contextMenuScrim);
        this.contextMenuCard = overlayContainer.findViewById(R.id.contextMenuCard);
        this.tvContextMenuHeader = overlayContainer.findViewById(R.id.tvContextMenuHeader);
        this.tvContextMenuSubtitle = overlayContainer.findViewById(R.id.tvContextMenuSubtitle);
        this.contextMenuScroll = overlayContainer.findViewById(R.id.contextMenuScroll);
        this.contextMenuItemsContainer = overlayContainer.findViewById(R.id.contextMenuItemsContainer);

        this.overlayLayoutListener = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (!enabled) return;
            int newW = right - left;
            int newH = bottom - top;
            handleContainerResize(newW, newH);
        };

        wireStaticControlListeners();
    }

    private void wireStaticControlListeners() {
        btnLeftClick.setOnClickListener(v -> performLeftClick());
        btnRightClick.setOnClickListener(v -> performRightClick());

        btnCollapseCursorBar.setOnClickListener(v -> {
            barCollapsed = !barCollapsed;
            trackpadArea.setVisibility(barCollapsed ? View.GONE : View.VISIBLE);
            btnCollapseCursorBar.setText(barCollapsed ? "+" : "−");
            floatingControlBar.post(() -> clampControlBarPosition(overlayRoot.getWidth(), overlayRoot.getHeight()));
        });

        btnCloseDesktopCursor.setOnClickListener(v -> {
            if (hostCallback != null) {
                hostCallback.onDisableDesktopModeRequested();
            }
        });

        contextMenuScrim.setOnClickListener(v -> dismissContextMenu());
        contextMenuCard.setOnClickListener(v -> {
            // Consume clicks inside menu card so they do not dismiss or leak to WebView
        });

        setupTrackpadTouch();
        setupFloatingBarDrag();
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupTrackpadTouch() {
        trackpadArea.setOnTouchListener((v, event) -> {
            if (!enabled) return false;
            int action = event.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    trackpadPointerId = event.getPointerId(0);
                    lastTrackpadX = event.getX(0);
                    lastTrackpadY = event.getY(0);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    int idx = event.findPointerIndex(trackpadPointerId);
                    if (idx < 0) return true;
                    float x = event.getX(idx);
                    float y = event.getY(idx);
                    float dx = (x - lastTrackpadX) * TRACKPAD_SENSITIVITY;
                    float dy = (y - lastTrackpadY) * TRACKPAD_SENSITIVITY;
                    lastTrackpadX = x;
                    lastTrackpadY = y;
                    moveCursorBy(dx, dy);
                    return true;
                }

                case MotionEvent.ACTION_POINTER_UP: {
                    int pointerIndex = event.getActionIndex();
                    int pointerId = event.getPointerId(pointerIndex);
                    if (pointerId == trackpadPointerId) {
                        int newIndex = pointerIndex == 0 ? 1 : 0;
                        if (newIndex < event.getPointerCount()) {
                            trackpadPointerId = event.getPointerId(newIndex);
                            lastTrackpadX = event.getX(newIndex);
                            lastTrackpadY = event.getY(newIndex);
                        } else {
                            trackpadPointerId = INVALID_POINTER_ID;
                        }
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    trackpadPointerId = INVALID_POINTER_ID;
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
            }
            return false;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupFloatingBarDrag() {
        barDragHandle.setOnTouchListener((v, event) -> {
            if (!enabled) return false;
            int action = event.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    barDragPointerId = event.getPointerId(0);
                    lastBarRawX = event.getRawX();
                    lastBarRawY = event.getRawY();
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    if (barDragPointerId == INVALID_POINTER_ID) return true;
                    float rawX = event.getRawX();
                    float rawY = event.getRawY();
                    float dx = rawX - lastBarRawX;
                    float dy = rawY - lastBarRawY;
                    lastBarRawX = rawX;
                    lastBarRawY = rawY;
                    barX += dx;
                    barY += dy;
                    clampControlBarPosition(overlayRoot.getWidth(), overlayRoot.getHeight());
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    barDragPointerId = INVALID_POINTER_ID;
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
            }
            return false;
        });
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isContextMenuOpen() {
        return enabled && contextMenuScrim.getVisibility() == View.VISIBLE;
    }

    public void enable() {
        if (enabled) {
            attachToActiveWebView();
            return;
        }
        enabled = true;
        currentHoverLabel = "";
        overlayRoot.setVisibility(View.VISIBLE);
        cursorView.setVisibility(View.VISIBLE);
        floatingControlBar.setVisibility(View.VISIBLE);
        contextMenuScrim.setVisibility(View.GONE);
        cursorPulseRing.setVisibility(View.GONE);

        overlayRoot.removeOnLayoutChangeListener(overlayLayoutListener);
        overlayRoot.addOnLayoutChangeListener(overlayLayoutListener);

        attachToActiveWebView();

        overlayRoot.post(() -> {
            if (!enabled) return;
            int w = overlayRoot.getWidth();
            int h = overlayRoot.getHeight();
            if (w > 0 && h > 0) {
                handleContainerResize(w, h);
            }
        });
    }

    public void disable() {
        if (!enabled && overlayRoot.getVisibility() == View.GONE) {
            return;
        }
        enabled = false;
        hoverPending = false;
        mainHandler.removeCallbacksAndMessages(null);
        overlayRoot.removeOnLayoutChangeListener(overlayLayoutListener);

        trackpadPointerId = INVALID_POINTER_ID;
        barDragPointerId = INVALID_POINTER_ID;
        currentHoverLabel = "";
        hasInitialLayout = false;
        barCollapsed = false;
        trackpadArea.setVisibility(View.VISIBLE);
        btnCollapseCursorBar.setText("−");

        clearPageCursorState(observedScrollWebView);
        detachScrollListener();

        dismissContextMenu();
        cursorPulseRing.animate().cancel();
        cursorPulseRing.setVisibility(View.GONE);
        cursorView.setVisibility(View.GONE);
        floatingControlBar.setVisibility(View.GONE);
        overlayRoot.setVisibility(View.GONE);
    }

    public void destroy() {
        disable();
        hasInitialLayout = false;
    }

    /**
     * Re-binds scroll tracking when active tab or page changes.
     */
    public void onActiveTabOrPageChanged() {
        dismissContextMenu();
        if (!enabled) return;
        attachToActiveWebView();
        scheduleHoverUpdate();
    }

    private void attachToActiveWebView() {
        GhostWebView active = hostCallback != null ? hostCallback.getActiveWebView() : null;
        if (observedScrollWebView == active) {
            return;
        }
        detachScrollListener();
        if (active != null && enabled) {
            observedScrollWebView = active;
            observedScrollWebView.setOnScrollListener((l, t, oldl, oldt) -> {
                if (!enabled) return;
                if (isContextMenuOpen()) {
                    dismissContextMenu();
                }
                scheduleHoverUpdate();
            });
        }
    }

    private void detachScrollListener() {
        if (observedScrollWebView != null) {
            observedScrollWebView.setOnScrollListener(null);
            observedScrollWebView = null;
        }
    }

    private void handleContainerResize(int newW, int newH) {
        if (newW <= 0 || newH <= 0) return;

        if (!hasInitialLayout) {
            hasInitialLayout = true;
            cursorX = newW * 0.5f;
            cursorY = newH * 0.42f;
            int barW = floatingControlBar.getWidth() > 0 ? floatingControlBar.getWidth() : (int) (220f * density);
            int barH = floatingControlBar.getHeight() > 0 ? floatingControlBar.getHeight() : (int) (164f * density);
            barX = newW - barW - edgeMarginPx;
            barY = newH - barH - edgeMarginPx;
        } else if (lastWidth > 0 && lastHeight > 0 && (newW != lastWidth || newH != lastHeight)) {
            if (newW != lastWidth) {
                // Orientation or window width changed: scale proportionally to preserve relative position
                cursorX = (cursorX / lastWidth) * newW;
                cursorY = (cursorY / lastHeight) * newH;
                barX = (barX / lastWidth) * newW;
                barY = (barY / lastHeight) * newH;
            }
            // If only height changed (e.g., IME keyboard opened/closed), keep pixel Y unless clamped
            if (isContextMenuOpen()) {
                dismissContextMenu();
            }
        }

        lastWidth = newW;
        lastHeight = newH;

        setCursorPosition(cursorX, cursorY, false);
        clampControlBarPosition(newW, newH);
    }

    private void moveCursorBy(float dx, float dy) {
        setCursorPosition(cursorX + dx, cursorY + dy, true);
    }

    private void setCursorPosition(float x, float y, boolean dispatchHover) {
        int w = overlayRoot.getWidth();
        int h = overlayRoot.getHeight();
        if (w <= 0 || h <= 0) return;

        cursorX = Math.max(0f, Math.min(w - 1f, x));
        cursorY = Math.max(0f, Math.min(h - 1f, y));

        cursorView.setTranslationX(cursorX - cursorHotspotOffsetPx);
        cursorView.setTranslationY(cursorY - cursorHotspotOffsetPx);
        updateCoordsDisplay();

        if (dispatchHover) {
            scheduleHoverUpdate();
        }
    }

    private void clampControlBarPosition(int containerW, int containerH) {
        if (containerW <= 0 || containerH <= 0) return;
        int barW = floatingControlBar.getWidth();
        int barH = floatingControlBar.getHeight();
        if (barW <= 0) barW = (int) (220f * density);
        if (barH <= 0) barH = (int) (164f * density);

        float maxBarX = Math.max(edgeMarginPx, containerW - barW - edgeMarginPx);
        float maxBarY = Math.max(edgeMarginPx, containerH - barH - edgeMarginPx);

        barX = Math.max(edgeMarginPx, Math.min(maxBarX, barX));
        barY = Math.max(edgeMarginPx, Math.min(maxBarY, barY));

        floatingControlBar.setTranslationX(barX);
        floatingControlBar.setTranslationY(barY);
    }

    private void updateCoordsDisplay() {
        String coords = String.format(Locale.US, "%d, %d", Math.round(cursorX), Math.round(cursorY));
        if (!TextUtils.isEmpty(currentHoverLabel)) {
            tvCursorCoords.setText(String.format(Locale.US, "%s • %s", coords, currentHoverLabel));
        } else {
            tvCursorCoords.setText(coords);
        }
    }

    private void scheduleHoverUpdate() {
        if (!enabled) return;
        long now = SystemClock.uptimeMillis();
        long elapsed = now - lastHoverDispatchMs;
        if (elapsed >= HOVER_THROTTLE_MS) {
            mainHandler.removeCallbacks(hoverRunnable);
            hoverPending = false;
            dispatchHoverUpdate();
        } else if (!hoverPending) {
            hoverPending = true;
            mainHandler.postDelayed(hoverRunnable, HOVER_THROTTLE_MS - elapsed);
        }
    }

    private void dispatchHoverUpdate() {
        hoverPending = false;
        if (!enabled) return;
        lastHoverDispatchMs = SystemClock.uptimeMillis();

        GhostWebView webView = hostCallback != null ? hostCallback.getActiveWebView() : null;
        if (webView == null || webView.getVisibility() != View.VISIBLE) {
            if (!TextUtils.isEmpty(currentHoverLabel)) {
                currentHoverLabel = "";
                updateCoordsDisplay();
            }
            return;
        }

        float[] targetCoords = mapOverlayPointToTargetView(webView, cursorX, cursorY);
        float tx = targetCoords[0];
        float ty = targetCoords[1];

        // 1. Native hover dispatch for CSS :hover support in Chromium (API 21+)
        try {
            long now = SystemClock.uptimeMillis();
            MotionEvent hoverEvent = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, tx, ty, 0);
            hoverEvent.setSource(InputDevice.SOURCE_MOUSE);
            webView.dispatchGenericMotionEvent(hoverEvent);
            hoverEvent.recycle();
        } catch (Exception ignored) {
        }

        // 2. DOM elementFromPoint hover hit-test (when JS is enabled)
        int viewW = webView.getWidth();
        int viewH = webView.getHeight();
        if (hostCallback != null && hostCallback.isJavaScriptEnabled() && viewW > 0 && viewH > 0) {
            float nx = Math.max(0f, Math.min(1f, tx / viewW));
            float ny = Math.max(0f, Math.min(1f, ty / viewH));
            webView.evaluateJavascript(buildHoverHitTestScript(nx, ny), value -> {
                if (!enabled) return;
                String kind = parseHoverKind(value);
                if (!kind.equals(currentHoverLabel)) {
                    currentHoverLabel = kind;
                    updateCoordsDisplay();
                }
            });
        }
    }

    // ==========================================
    // Left Click & Right Click Dispatch
    // ==========================================

    public void performLeftClick() {
        if (!enabled) return;
        dismissContextMenu();
        animateCursorPulse();

        View targetView = resolveTargetView();
        if (targetView == null || !targetView.isAttachedToWindow()) return;

        float[] targetCoords = mapOverlayPointToTargetView(targetView, cursorX, cursorY);
        float tx = targetCoords[0];
        float ty = targetCoords[1];

        if (targetView instanceof GhostWebView && hostCallback != null) {
            hostCallback.onFocusWebViewRequested();
        }

        // Dispatch a trusted native MotionEvent sequence (ACTION_DOWN -> ACTION_UP).
        // Dispatching synchronously with incremented eventTime prevents race conditions
        // on rapid double-clicks while guaranteeing link clicks, input focus + IME keyboard,
        // JS-blocked pages, and cross-origin iframes all work natively.
        long downTime = SystemClock.uptimeMillis();
        MotionEvent downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, tx, ty, 0);
        downEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        targetView.dispatchTouchEvent(downEvent);
        downEvent.recycle();

        MotionEvent upEvent = MotionEvent.obtain(
                downTime, downTime + LEFT_CLICK_TAP_DURATION_MS, MotionEvent.ACTION_UP, tx, ty, 0);
        upEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        targetView.dispatchTouchEvent(upEvent);
        upEvent.recycle();
    }

    public void performRightClick() {
        if (!enabled) return;
        dismissContextMenu();
        animateCursorPulse();

        GhostWebView webView = hostCallback != null ? hostCallback.getActiveWebView() : null;
        if (webView == null || webView.getVisibility() != View.VISIBLE) {
            showFallbackContextMenu(null, false, false);
            return;
        }

        int viewW = webView.getWidth();
        int viewH = webView.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            showFallbackContextMenu(null, false, false);
            return;
        }

        if (hostCallback == null || !hostCallback.isJavaScriptEnabled()) {
            // JS is blocked: skip evaluateJavascript and open in-app fallback directly
            showFallbackContextMenu(null, false, true);
            return;
        }

        float[] targetCoords = mapOverlayPointToTargetView(webView, cursorX, cursorY);
        float nx = Math.max(0f, Math.min(1f, targetCoords[0] / viewW));
        float ny = Math.max(0f, Math.min(1f, targetCoords[1] / viewH));

        webView.evaluateJavascript(buildRightClickScript(nx, ny), value -> {
            if (!enabled) return;
            HitPayload payload = parseHitPayload(value);
            if (payload != null && payload.defaultPrevented && !payload.crossOriginFrame) {
                // Page handled right-click with its own custom context menu (e.preventDefault()).
                return;
            }
            boolean isCrossOrigin = payload != null && payload.crossOriginFrame;
            showFallbackContextMenu(payload, isCrossOrigin, false);
        });
    }

    private View resolveTargetView() {
        if (hostCallback == null) return null;
        GhostWebView webView = hostCallback.getActiveWebView();
        if (webView != null && webView.getVisibility() == View.VISIBLE) {
            return webView;
        }
        return hostCallback.getActiveContentView();
    }

    private float[] mapOverlayPointToTargetView(View targetView, float ox, float oy) {
        int[] overlayLoc = new int[2];
        int[] targetLoc = new int[2];
        overlayRoot.getLocationInWindow(overlayLoc);
        targetView.getLocationInWindow(targetLoc);

        float tx = (overlayLoc[0] + ox) - targetLoc[0];
        float ty = (overlayLoc[1] + oy) - targetLoc[1];
        if (targetView.getWidth() > 0 && targetView.getHeight() > 0) {
            tx = Math.max(0f, Math.min(targetView.getWidth() - 1f, tx));
            ty = Math.max(0f, Math.min(targetView.getHeight() - 1f, ty));
        }
        return new float[]{tx, ty};
    }

    private void animateCursorPulse() {
        float ringHalf = (28f * density) * 0.5f;
        cursorPulseRing.animate().cancel();
        cursorPulseRing.setTranslationX(cursorX - ringHalf);
        cursorPulseRing.setTranslationY(cursorY - ringHalf);
        cursorPulseRing.setScaleX(0.55f);
        cursorPulseRing.setScaleY(0.55f);
        cursorPulseRing.setAlpha(0.95f);
        cursorPulseRing.setVisibility(View.VISIBLE);
        cursorPulseRing.animate()
                .scaleX(1.35f)
                .scaleY(1.35f)
                .alpha(0f)
                .setDuration(220L)
                .withEndAction(() -> cursorPulseRing.setVisibility(View.GONE))
                .start();
    }

    // ==========================================
    // Custom In-App Context Menu Fallback
    // ==========================================

    private void showFallbackContextMenu(HitPayload payload, boolean isCrossOrigin, boolean jsBlocked) {
        if (!enabled) return;

        contextMenuItemsContainer.removeAllViews();

        final GhostWebView webView = hostCallback != null ? hostCallback.getActiveWebView() : null;
        final boolean webVisible = webView != null && webView.getVisibility() == View.VISIBLE;
        final String pageUrl = webVisible ? webView.getUrl() : null;

        // Header & Subtitle
        if (isCrossOrigin) {
            tvContextMenuHeader.setText(payload != null && !TextUtils.isEmpty(payload.frameSrc)
                    ? payload.frameSrc
                    : "Cross-Origin Frame");
            tvContextMenuSubtitle.setText(R.string.ctx_cross_origin_notice);
            tvContextMenuSubtitle.setVisibility(View.VISIBLE);
        } else if (jsBlocked) {
            tvContextMenuHeader.setText(!TextUtils.isEmpty(pageUrl) ? pageUrl : context.getString(R.string.ctx_page_actions));
            tvContextMenuSubtitle.setText(R.string.ctx_js_blocked_notice);
            tvContextMenuSubtitle.setVisibility(View.VISIBLE);
        } else if (payload != null && !TextUtils.isEmpty(payload.href)) {
            tvContextMenuHeader.setText(payload.href);
            tvContextMenuSubtitle.setVisibility(View.GONE);
        } else if (payload != null && !TextUtils.isEmpty(payload.imgSrc)) {
            tvContextMenuHeader.setText(payload.imgSrc);
            tvContextMenuSubtitle.setVisibility(View.GONE);
        } else if (payload != null && !TextUtils.isEmpty(payload.tagName)) {
            tvContextMenuHeader.setText(String.format(Locale.US, "<%s>", payload.tagName.toLowerCase(Locale.US)));
            tvContextMenuSubtitle.setVisibility(View.GONE);
        } else {
            tvContextMenuHeader.setText(R.string.ctx_page_actions);
            tvContextMenuSubtitle.setVisibility(View.GONE);
        }

        // 1. Link items
        if (payload != null && !TextUtils.isEmpty(payload.href)) {
            final String href = payload.href;
            addContextMenuItem(context.getString(R.string.ctx_open_link), () -> {
                if (hostCallback != null) hostCallback.onOpenUrlInCurrentTab(href);
            });
            addContextMenuItem(context.getString(R.string.open_new_tab), () -> {
                if (hostCallback != null) hostCallback.onOpenUrlInNewTab(href);
            });
            addContextMenuItem(context.getString(R.string.copy_link), () -> {
                if (hostCallback != null) hostCallback.onCopyText(href, context.getString(R.string.link_copied));
            });
            addContextMenuItem(context.getString(R.string.share_link), () -> {
                if (hostCallback != null) hostCallback.onShareUrl(href);
            });
            addContextMenuDivider();
        }

        // 2. Image items
        if (payload != null && !TextUtils.isEmpty(payload.imgSrc)) {
            final String imgSrc = payload.imgSrc;
            addContextMenuItem(context.getString(R.string.ctx_open_image), () -> {
                if (hostCallback != null) hostCallback.onOpenUrlInNewTab(imgSrc);
            });
            addContextMenuItem(context.getString(R.string.download_image), () -> {
                if (hostCallback != null) hostCallback.onDownloadUrl(imgSrc);
            });
            addContextMenuItem(context.getString(R.string.ctx_copy_image_url), () -> {
                if (hostCallback != null) hostCallback.onCopyText(imgSrc, context.getString(R.string.link_copied));
            });
            addContextMenuDivider();
        }

        // 3. Media items
        if (payload != null && !TextUtils.isEmpty(payload.mediaSrc)) {
            final String mediaSrc = payload.mediaSrc;
            addContextMenuItem(context.getString(R.string.ctx_open_media), () -> {
                if (hostCallback != null) hostCallback.onOpenUrlInNewTab(mediaSrc);
            });
            addContextMenuItem(context.getString(R.string.ctx_copy_media_url), () -> {
                if (hostCallback != null) hostCallback.onCopyText(mediaSrc, context.getString(R.string.link_copied));
            });
            addContextMenuDivider();
        }

        // 4. Text selection
        if (payload != null && !TextUtils.isEmpty(payload.selection)) {
            final String sel = payload.selection;
            addContextMenuItem(context.getString(R.string.ctx_copy_selection), () -> {
                if (hostCallback != null) hostCallback.onCopyText(sel, context.getString(R.string.ctx_text_copied));
            });
            addContextMenuDivider();
        }

        // 5. Editable input actions
        if (payload != null && payload.editable && webVisible) {
            final String clipText = readClipboardText();
            if (!TextUtils.isEmpty(clipText)) {
                addContextMenuItem(context.getString(R.string.ctx_paste), () -> pasteTextIntoTarget(webView, clipText));
            }
            addContextMenuItem(context.getString(R.string.ctx_select_all), () -> selectAllInTarget(webView));
            addContextMenuDivider();
        }

        // 6. JS-blocked fallback using WebView HitTestResult when possible
        if (jsBlocked && webVisible) {
            WebView.HitTestResult hit = webView.getHitTestResult();
            if (hit != null && !TextUtils.isEmpty(hit.getExtra())) {
                int type = hit.getType();
                final String extra = hit.getExtra();
                if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE || type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                    addContextMenuItem(context.getString(R.string.open_new_tab), () -> {
                        if (hostCallback != null) hostCallback.onOpenUrlInNewTab(extra);
                    });
                    addContextMenuItem(context.getString(R.string.copy_link), () -> {
                        if (hostCallback != null) hostCallback.onCopyText(extra, context.getString(R.string.link_copied));
                    });
                    addContextMenuDivider();
                } else if (type == WebView.HitTestResult.IMAGE_TYPE) {
                    addContextMenuItem(context.getString(R.string.download_image), () -> {
                        if (hostCallback != null) hostCallback.onDownloadUrl(extra);
                    });
                    addContextMenuDivider();
                }
            }
        }

        // 7. Page / Browser Actions
        if (webVisible) {
            if (webView.canGoBack()) {
                addContextMenuItem(context.getString(R.string.ctx_back), () -> {
                    if (hostCallback != null) hostCallback.onNavigateBack();
                });
            }
            if (webView.canGoForward()) {
                addContextMenuItem(context.getString(R.string.ctx_forward), () -> {
                    if (hostCallback != null) hostCallback.onNavigateForward();
                });
            }
            addContextMenuItem(context.getString(R.string.ctx_reload), () -> {
                if (hostCallback != null) hostCallback.onReloadPage();
            });
            if (!TextUtils.isEmpty(pageUrl) && !pageUrl.equalsIgnoreCase("about:blank")) {
                addContextMenuItem(context.getString(R.string.ctx_copy_page_url), () -> {
                    if (hostCallback != null) hostCallback.onCopyText(pageUrl, context.getString(R.string.link_copied));
                });
            }
            addContextMenuItem(context.getString(R.string.ctx_find_in_page), () -> {
                if (hostCallback != null) hostCallback.onOpenFindInPage();
            });
        } else {
            addContextMenuItem(context.getString(R.string.ctx_disable_desktop), () -> {
                if (hostCallback != null) hostCallback.onDisableDesktopModeRequested();
            });
        }

        positionAndShowContextMenu();
    }

    private void addContextMenuItem(String label, Runnable action) {
        TextView item = new TextView(context);
        item.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        int hPad = (int) (10f * density);
        int vPad = (int) (9f * density);
        item.setPadding(hPad, vPad, hPad, vPad);
        item.setText(label);
        item.setTextColor(context.getResources().getColor(R.color.ghost_text_primary));
        item.setTextSize(12f);
        item.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        item.setSingleLine(true);
        item.setEllipsize(TextUtils.TruncateAt.END);
        item.setBackgroundResource(android.R.drawable.list_selector_background);
        item.setFocusable(false);
        item.setOnClickListener(v -> {
            dismissContextMenu();
            if (action != null) action.run();
        });
        contextMenuItemsContainer.addView(item);
    }

    private void addContextMenuDivider() {
        int count = contextMenuItemsContainer.getChildCount();
        if (count == 0) return;
        View divider = new View(context);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, (int) density));
        lp.topMargin = (int) (2f * density);
        lp.bottomMargin = (int) (2f * density);
        divider.setLayoutParams(lp);
        divider.setBackgroundColor(context.getResources().getColor(R.color.ghost_border));
        contextMenuItemsContainer.addView(divider);
    }

    private void positionAndShowContextMenu() {
        int containerW = overlayRoot.getWidth();
        int containerH = overlayRoot.getHeight();
        if (containerW <= 0 || containerH <= 0) return;

        int maxScrollH = Math.max((int) (140f * density), (int) (containerH * 0.45f));
        ViewGroup.LayoutParams scrollLp = contextMenuScroll.getLayoutParams();
        if (scrollLp != null) {
            scrollLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            contextMenuScroll.setLayoutParams(scrollLp);
        }

        int cardW = (int) (232f * density);
        int maxAllowedH = Math.max((int) (180f * density), containerH - (int) (2 * edgeMarginPx));
        contextMenuCard.measure(
                View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxAllowedH, View.MeasureSpec.AT_MOST)
        );
        int measuredW = contextMenuCard.getMeasuredWidth();
        int measuredH = Math.min(contextMenuCard.getMeasuredHeight(), maxAllowedH);

        if (contextMenuCard.getMeasuredHeight() > maxScrollH && scrollLp != null) {
            scrollLp.height = maxScrollH;
            contextMenuScroll.setLayoutParams(scrollLp);
            contextMenuCard.measure(
                    View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxAllowedH, View.MeasureSpec.AT_MOST)
            );
            measuredH = contextMenuCard.getMeasuredHeight();
        }

        float offset = 6f * density;
        float targetX = cursorX + offset;
        if (targetX + measuredW > containerW - edgeMarginPx) {
            targetX = cursorX - measuredW - offset;
        }
        targetX = Math.max(edgeMarginPx, Math.min(containerW - measuredW - edgeMarginPx, targetX));

        float targetY = cursorY + offset;
        if (targetY + measuredH > containerH - edgeMarginPx) {
            targetY = cursorY - measuredH - offset;
        }
        targetY = Math.max(edgeMarginPx, Math.min(containerH - measuredH - edgeMarginPx, targetY));

        contextMenuCard.setTranslationX(targetX);
        contextMenuCard.setTranslationY(targetY);
        contextMenuScrim.setVisibility(View.VISIBLE);
    }

    public void dismissContextMenu() {
        if (contextMenuScrim.getVisibility() == View.VISIBLE) {
            contextMenuScrim.setVisibility(View.GONE);
            contextMenuItemsContainer.removeAllViews();
        }
        GhostWebView webView = hostCallback != null ? hostCallback.getActiveWebView() : null;
        if (webView != null && hostCallback != null && hostCallback.isJavaScriptEnabled()) {
            webView.evaluateJavascript("window.__ghostlyCtxTarget = null;", null);
        }
    }

    private String readClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).coerceToText(context);
                    return cs != null ? cs.toString() : null;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void pasteTextIntoTarget(GhostWebView webView, String text) {
        if (webView == null || TextUtils.isEmpty(text)) return;
        String quoted = JSONObject.quote(text);
        String js = "(function(txt){"
                + "var el=window.__ghostlyCtxTarget;"
                + "if(!el)return;"
                + "var d=el.ownerDocument||document;"
                + "try{el.focus();}catch(e){}"
                + "if(typeof el.setRangeText==='function'&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){"
                + "var s=(typeof el.selectionStart==='number')?el.selectionStart:(el.value||'').length;"
                + "var e=(typeof el.selectionEnd==='number')?el.selectionEnd:s;"
                + "el.setRangeText(txt,s,e,'end');"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "}else if(el.isContentEditable){"
                + "var ok=false;try{ok=d.execCommand('insertText',false,txt);}catch(err){ok=false;}"
                + "if(!ok){el.textContent=(el.textContent||'')+txt;}"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "}"
                + "})(" + quoted + ");";
        webView.evaluateJavascript(js, null);
    }

    private void selectAllInTarget(GhostWebView webView) {
        if (webView == null) return;
        String js = "(function(){"
                + "var el=window.__ghostlyCtxTarget;"
                + "if(!el)return;"
                + "var d=el.ownerDocument||document;"
                + "try{el.focus();}catch(e){}"
                + "if(typeof el.select==='function'&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){"
                + "el.select();"
                + "}else{try{d.execCommand('selectAll',false,null);}catch(e){}}"
                + "})();";
        webView.evaluateJavascript(js, null);
    }

    private void clearPageCursorState(GhostWebView webView) {
        if (webView != null && hostCallback != null && hostCallback.isJavaScriptEnabled()) {
            try {
                webView.evaluateJavascript(
                        "window.__ghostlyCtxTarget=null;window.__ghostlyLastHoverEl=null;", null);
            } catch (Exception ignored) {
            }
        }
    }

    // ==========================================
    // JavaScript Hit-Testing & Right Click Scripts
    // ==========================================

    private String buildHitTestPreludeJs() {
        return "var vv=window.visualViewport;"
                + "var cx=vv?(vv.offsetLeft+nx*vv.width):(nx*window.innerWidth);"
                + "var cy=vv?(vv.offsetTop+ny*vv.height):(ny*window.innerHeight);"
                + "if(!isFinite(cx))cx=0;if(!isFinite(cy))cy=0;"
                + "cx=Math.max(0,Math.min(Math.max(1,window.innerWidth||1)-1,cx));"
                + "cy=Math.max(0,Math.min(Math.max(1,window.innerHeight||1)-1,cy));"
                + "var doc=document,win=window,lx=cx,ly=cy,el=doc.elementFromPoint(lx,ly),xOrigin=false,frameSrc='',d=0;"
                + "while(el&&(el.tagName||'').toUpperCase()==='IFRAME'&&d<6){d++;"
                + "try{var sd=el.contentDocument||(el.contentWindow&&el.contentWindow.document);"
                + "if(!sd){xOrigin=true;frameSrc=el.src||'';break;}"
                + "var r=el.getBoundingClientRect();"
                + "lx=lx-r.left-(el.clientLeft||0);ly=ly-r.top-(el.clientTop||0);"
                + "doc=sd;win=doc.defaultView||win;el=doc.elementFromPoint(lx,ly);"
                + "}catch(e){xOrigin=true;frameSrc=el.src||'';break;}}";
    }

    private String buildHoverHitTestScript(float nx, float ny) {
        return String.format(Locale.US,
                "(function(nx,ny){try{"
                        + buildHitTestPreludeJs()
                        + "if(xOrigin)return 'IFRAME';"
                        + "if(!el)return '';"
                        + "var prev=window.__ghostlyLastHoverEl;"
                        + "if(prev&&prev!==el){try{prev.dispatchEvent(new MouseEvent('mouseout',{bubbles:true,cancelable:true,composed:true,clientX:lx,clientY:ly}));}catch(e){}}"
                        + "if(prev!==el){try{el.dispatchEvent(new MouseEvent('mouseover',{bubbles:true,cancelable:true,composed:true,view:win,clientX:lx,clientY:ly}));}catch(e){}}"
                        + "try{el.dispatchEvent(new MouseEvent('mousemove',{bubbles:true,cancelable:true,composed:true,view:win,clientX:lx,clientY:ly}));}catch(e){}"
                        + "window.__ghostlyLastHoverEl=el;"
                        + "if(el.closest&&el.closest('a[href]'))return 'LINK';"
                        + "var tag=(el.tagName||'').toUpperCase();"
                        + "if(tag==='INPUT'||tag==='TEXTAREA'||el.isContentEditable)return 'INPUT';"
                        + "if(tag==='BUTTON'||(el.closest&&el.closest('button,[role=\"button\"]')))return 'BTN';"
                        + "if(tag==='IMG')return 'IMG';"
                        + "return '';"
                        + "}catch(e){return '';}"
                        + "})(%.6f,%.6f);",
                nx, ny);
    }

    private String buildRightClickScript(float nx, float ny) {
        return String.format(Locale.US,
                "(function(nx,ny){try{"
                        + buildHitTestPreludeJs()
                        + "if(!el&&!xOrigin){el=doc.body||doc.documentElement;}"
                        + "var prevented=false;"
                        + "if(el&&!xOrigin){"
                        + "window.__ghostlyCtxTarget=el;"
                        + "var sx=(win.screenX||0)+lx,sy=(win.screenY||0)+ly;"
                        + "if(typeof win.PointerEvent==='function'){"
                        + "try{el.dispatchEvent(new win.PointerEvent('pointerdown',{bubbles:true,cancelable:true,composed:true,view:win,pointerType:'mouse',isPrimary:true,clientX:lx,clientY:ly,screenX:sx,screenY:sy,button:2,buttons:2}));}catch(e){}"
                        + "}"
                        + "try{el.dispatchEvent(new win.MouseEvent('mousedown',{bubbles:true,cancelable:true,composed:true,view:win,detail:1,clientX:lx,clientY:ly,screenX:sx,screenY:sy,button:2,buttons:2,which:3}));}catch(e){}"
                        + "if(typeof win.PointerEvent==='function'){"
                        + "try{el.dispatchEvent(new win.PointerEvent('pointerup',{bubbles:true,cancelable:true,composed:true,view:win,pointerType:'mouse',isPrimary:true,clientX:lx,clientY:ly,screenX:sx,screenY:sy,button:2,buttons:0}));}catch(e){}"
                        + "}"
                        + "try{el.dispatchEvent(new win.MouseEvent('mouseup',{bubbles:true,cancelable:true,composed:true,view:win,detail:1,clientX:lx,clientY:ly,screenX:sx,screenY:sy,button:2,buttons:0,which:3}));}catch(e){}"
                        + "var ctxEvt=new win.MouseEvent('contextmenu',{bubbles:true,cancelable:true,composed:true,view:win,detail:1,clientX:lx,clientY:ly,screenX:sx,screenY:sy,button:2,buttons:0,which:3});"
                        + "prevented=!el.dispatchEvent(ctxEvt);"
                        + "}else{window.__ghostlyCtxTarget=null;}"
                        + "var linkEl=(!xOrigin&&el&&el.closest)?el.closest('a[href]'):null;"
                        + "var imgTag=(!xOrigin&&el)?((el.tagName||'').toUpperCase()==='IMG'):false;"
                        + "var imgEl=(!xOrigin&&el)?(imgTag?el:(el.closest?el.closest('img[src]'):null)):null;"
                        + "var mediaEl=(!xOrigin&&el&&el.closest)?el.closest('video,audio'):null;"
                        + "var mediaSrc='';if(mediaEl){mediaSrc=mediaEl.currentSrc||mediaEl.src||'';}"
                        + "var editable=false;"
                        + "if(!xOrigin&&el){"
                        + "var t=(el.tagName||'').toUpperCase();"
                        + "editable=!!(el.isContentEditable||(t==='TEXTAREA'&&!el.readOnly&&!el.disabled)||(t==='INPUT'&&!el.readOnly&&!el.disabled&&/^(text|search|url|tel|email|password|number|)$/i.test(el.type||'')));"
                        + "}"
                        + "var sel='';try{sel=(win.getSelection?win.getSelection().toString():'').trim();}catch(e){}"
                        + "return JSON.stringify({"
                        + "found:!!el,"
                        + "defaultPrevented:prevented,"
                        + "crossOriginFrame:xOrigin,"
                        + "frameSrc:frameSrc,"
                        + "tagName:el?(el.tagName||''):'',"
                        + "href:linkEl?(linkEl.href||''):'',"
                        + "imgSrc:imgEl?(imgEl.currentSrc||imgEl.src||''):'',"
                        + "mediaSrc:mediaSrc,"
                        + "editable:editable,"
                        + "selection:sel"
                        + "});"
                        + "}catch(err){return JSON.stringify({found:false,defaultPrevented:false,crossOriginFrame:false});}"
                        + "})(%.6f,%.6f);",
                nx, ny);
    }

    private String parseHoverKind(String evalResult) {
        if (evalResult == null || "null".equals(evalResult)) return "";
        try {
            Object parsed = new JSONTokener(evalResult).nextValue();
            if (parsed instanceof String) {
                return (String) parsed;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private HitPayload parseHitPayload(String evalResult) {
        if (evalResult == null || "null".equals(evalResult)) return null;
        try {
            Object parsed = new JSONTokener(evalResult).nextValue();
            JSONObject obj;
            if (parsed instanceof String) {
                obj = new JSONObject((String) parsed);
            } else if (parsed instanceof JSONObject) {
                obj = (JSONObject) parsed;
            } else {
                return null;
            }
            HitPayload p = new HitPayload();
            p.defaultPrevented = obj.optBoolean("defaultPrevented", false);
            p.crossOriginFrame = obj.optBoolean("crossOriginFrame", false);
            p.frameSrc = obj.optString("frameSrc", "");
            p.tagName = obj.optString("tagName", "");
            p.href = obj.optString("href", "");
            p.imgSrc = obj.optString("imgSrc", "");
            p.mediaSrc = obj.optString("mediaSrc", "");
            p.editable = obj.optBoolean("editable", false);
            p.selection = obj.optString("selection", "");
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    private static class HitPayload {
        boolean defaultPrevented;
        boolean crossOriginFrame;
        String frameSrc;
        String tagName;
        String href;
        String imgSrc;
        String mediaSrc;
        boolean editable;
        String selection;
    }
}
