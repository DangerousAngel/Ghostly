package da.ghostly.com;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.ImageView;

/**
 * VirtualCursorView
 * Non-interactive virtual mouse pointer overlay.
 * Always returns false from touch dispatch so touches pass straight through to the
 * underlying WebView or browser content (Android View equivalent of CSS pointer-events: none).
 */
public class VirtualCursorView extends ImageView {

    public VirtualCursorView(Context context) {
        super(context);
        init();
    }

    public VirtualCursorView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public VirtualCursorView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setClickable(false);
        setFocusable(false);
        setFocusableInTouchMode(false);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    @Override
    public boolean performClick() {
        return false;
    }
}
