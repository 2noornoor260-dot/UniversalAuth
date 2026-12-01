package ax.nd.faceunlock.util;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.SurfaceView;

import ax.nd.faceunlock.R;

public class CircleSurfaceView extends SurfaceView {
    private float mProgress = 0.0f;
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRectF = new RectF();
    private final Path mClipPath = new Path();
    private int mProgressBgColor;
    private int mThemeColor;

    public CircleSurfaceView(Context context) {
        super(context);
        initColors(context);
    }

    public CircleSurfaceView(Context context, AttributeSet attributeSet) {
        super(context, attributeSet);
        initColors(context);
    }

    public CircleSurfaceView(Context context, AttributeSet attributeSet, int i) {
        super(context, attributeSet, i);
        initColors(context);
    }

    private void initColors(Context context) {
        mProgressBgColor = context.getColor(R.color.enroll_progress_bar);
        mThemeColor = context.getColor(R.color.theme_color);
    }

    public void setPercent(float f) {
        if (f >= 0.0f && f <= 100.0f && Math.abs(mProgress - f) > 0.01f) {
            mProgress = f;
            invalidate();
        }
    }

    @Override
    public void draw(Canvas canvas) {
        float cx = getMeasuredWidth() * 0.5f;
        float cy = getMeasuredHeight() * 0.5f;
        float radius = Math.min(cx, cy);
        mRectF.set(cx - radius, cy - radius, cx + radius, cy + radius);

        mPaint.setColor(mProgressBgColor);
        canvas.drawArc(mRectF, 270.0f, 360.0f, true, mPaint);

        mPaint.setColor(mThemeColor);
        canvas.drawArc(mRectF, 270.0f, mProgress * 3.6f, true, mPaint);

        mClipPath.reset();
        mClipPath.addCircle(cx, cy, radius * 0.96f, Path.Direction.CCW);
        canvas.save();
        canvas.clipPath(mClipPath);
        super.draw(canvas);
        canvas.restore();
    }
}
