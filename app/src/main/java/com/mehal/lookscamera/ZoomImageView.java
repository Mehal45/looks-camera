package com.mehal.lookscamera;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** A photo you can pinch, double-tap and drag. At normal size, sideways swipes go to the pager. */
final class ZoomImageView extends ImageView {
    private final ScaleGestureDetector pinch;
    private final GestureDetector taps;
    private float zoom = 1, tx = 0, ty = 0;

    ZoomImageView(Context c) {
        super(c);
        setScaleType(ScaleType.MATRIX);
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                zoomTo(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        taps = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                zoomTo(zoom > 1.05f ? 1 : 3, e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (zoom <= 1) return false;
                tx -= dx;
                ty -= dy;
                place();
                return true;
            }
        });
    }

    private void zoomTo(float z, float fx, float fy) {
        z = Math.max(1, Math.min(8, z));
        float k = z / zoom, cx = getWidth() / 2f, cy = getHeight() / 2f;
        tx = (fx - cx) * (1 - k) + tx * k;
        ty = (fy - cy) * (1 - k) + ty * k;
        zoom = z;
        place();
    }

    private void place() {
        Drawable d = getDrawable();
        if (d == null || getWidth() == 0 || d.getIntrinsicWidth() <= 0) return;
        float iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        float s = Math.min(getWidth() / iw, getHeight() / ih) * zoom;
        float mx = Math.max(0, (iw * s - getWidth()) / 2), my = Math.max(0, (ih * s - getHeight()) / 2);
        tx = Math.max(-mx, Math.min(mx, tx));
        ty = Math.max(-my, Math.min(my, ty));
        Matrix m = new Matrix();
        m.postScale(s, s);
        m.postTranslate((getWidth() - iw * s) / 2 + tx, (getHeight() - ih * s) / 2 + ty);
        setImageMatrix(m);
    }

    @Override
    public void setImageDrawable(Drawable d) {
        super.setImageDrawable(d);
        zoom = 1;
        tx = ty = 0;
        place();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        place();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(zoom > 1 || e.getPointerCount() > 1);
        pinch.onTouchEvent(e);
        if (!pinch.isInProgress()) taps.onTouchEvent(e);
        return true;
    }
}
