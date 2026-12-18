package dev.stickerfiesta.stickers;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

import androidx.graphics.shapes.Morph;
import androidx.graphics.shapes.RoundedPolygon;
import androidx.graphics.shapes.Shapes_androidKt;

import com.google.android.material.shape.MaterialShapes;

/**
 * Curated Material 3 Expressive shapes that mask stickers cleanly in the library grid
 * and expand gracefully into the top-left hero quadrant of the pack detail screen.
 * Asymmetric, spiky, or cleft shapes (triangles, arrows, hearts, ghosts, sharp bursts, etc.)
 * are intentionally excluded so the top-left quadrant always covers the header cleanly.
 */
final class ExpressiveShapes {
    static final float RESTING_ROTATION_DEG = 18f;

    private static final RoundedPolygon[] POLYGONS = {
            MaterialShapes.COOKIE_9,
            MaterialShapes.CLOVER_8,
            MaterialShapes.COOKIE_6,
            MaterialShapes.FLOWER,
            MaterialShapes.COOKIE_12,
            MaterialShapes.SOFT_BURST,
            MaterialShapes.COOKIE_7,
            MaterialShapes.SUNNY,
            MaterialShapes.CLOVER_4,
            MaterialShapes.VERY_SUNNY,
            MaterialShapes.CIRCLE,
    };

    private static final Path[] NORMALIZED_PATHS = new Path[POLYGONS.length];

    private ExpressiveShapes() {}

    static int count() {
        return POLYGONS.length;
    }

    static int indexForKey(String key) {
        if (key == null || key.isEmpty()) return 0;
        return Math.floorMod(key.hashCode(), POLYGONS.length);
    }

    static Path normalizedPath(int index) {
        int safe = Math.floorMod(index, POLYGONS.length);
        Path cached = NORMALIZED_PATHS[safe];
        if (cached != null) return cached;
        synchronized (NORMALIZED_PATHS) {
            cached = NORMALIZED_PATHS[safe];
            if (cached == null) {
                RoundedPolygon normalized = MaterialShapes.normalize(POLYGONS[safe], true);
                cached = Shapes_androidKt.toPath(normalized);
                NORMALIZED_PATHS[safe] = cached;
            }
            return cached;
        }
    }

    /**
     * Expressive shape container used for each Home Screen pack tile (and shaped badges).
     * Draws the tinted shape fill and strictly clips all child views (stickers) to the shape path.
     */
    static final class ShapeClipLayout extends FrameLayout {
        private final Path basePath;
        private final Path drawPath = new Path();
        private final Matrix matrix = new Matrix();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ShapeClipLayout(Context context, int shapeIndex, int fillColor) {
            super(context);
            this.basePath = normalizedPath(shapeIndex);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fillColor);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            updatePath(w, h);
        }

        private void updatePath(int w, int h) {
            if (w <= 0 || h <= 0) return;
            float size = Math.min(w, h);
            float dx = (w - size) / 2f;
            float dy = (h - size) / 2f;
            matrix.reset();
            matrix.postScale(size, size);
            matrix.postTranslate(dx, dy);
            basePath.transform(matrix, drawPath);
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            if (drawPath.isEmpty()) {
                super.dispatchDraw(canvas);
                return;
            }
            canvas.drawPath(drawPath, paint);
            int save = canvas.save();
            canvas.clipPath(drawPath);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }
    }

    /**
     * Full-bleed expressive shape used on Pack Detail.
     * Supports animating smoothly (with gentle rotation) from a grid tile's exact (cx, cy, radius)
     * into the giant top-left quadrant covering the pack header and hero sticker, while exposing
     * its live Path so the hero sticker is strictly clipped to the shape boundary at every frame.
     */
    static final class HeroQuadrantView extends View {
        private final Path basePath;
        private final Path drawPath = new Path();
        private final Matrix matrix = new Matrix();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float cx;
        private float cy;
        private float radius;
        private float rotationDeg = RESTING_ROTATION_DEG;
        private boolean customTransform;
        private int topInsetPx;
        private View maskedTarget;

        HeroQuadrantView(Context context, int shapeIndex, int fillColor) {
            super(context);
            this.basePath = normalizedPath(shapeIndex);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fillColor);
        }

        void setMaskedTarget(View target) {
            this.maskedTarget = target;
        }

        Path currentPath() {
            return drawPath;
        }

        void setTopInsetPx(int topInsetPx) {
            if (this.topInsetPx == topInsetPx) return;
            this.topInsetPx = topInsetPx;
            if (!customTransform) {
                applyRestingTransform(getWidth());
                invalidate();
                if (maskedTarget != null) maskedTarget.invalidate();
            }
        }

        void computeRestingTransform(int width, float[] outCxCyR) {
            float w = Math.max(1, width);
            outCxCyR[0] = w * 0.16f;
            outCxCyR[1] = topInsetPx - w * 0.04f;
            outCxCyR[2] = w * 0.88f;
        }

        void setTransform(float cx, float cy, float radius, float rotationDeg) {
            this.customTransform = true;
            this.cx = cx;
            this.cy = cy;
            this.radius = Math.max(1f, radius);
            this.rotationDeg = rotationDeg;
            rebuildPath();
            invalidate();
            if (maskedTarget != null) maskedTarget.invalidate();
        }

        void setResting() {
            this.customTransform = false;
            applyRestingTransform(getWidth());
            invalidate();
            if (maskedTarget != null) maskedTarget.invalidate();
        }

        private void applyRestingTransform(int width) {
            if (width <= 0) return;
            float[] rest = new float[3];
            computeRestingTransform(width, rest);
            this.cx = rest[0];
            this.cy = rest[1];
            this.radius = rest[2];
            this.rotationDeg = RESTING_ROTATION_DEG;
            rebuildPath();
        }

        private void rebuildPath() {
            matrix.reset();
            matrix.postTranslate(-0.5f, -0.5f);
            if (rotationDeg != 0f) matrix.postRotate(rotationDeg);
            matrix.postScale(radius * 2f, radius * 2f);
            matrix.postTranslate(cx, cy);
            basePath.transform(matrix, drawPath);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (!customTransform) applyRestingTransform(w);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (!drawPath.isEmpty()) canvas.drawPath(drawPath, paint);
        }
    }

    /**
     * Smooth, jitter-free Material 3 Expressive morphing loading indicator.
     * Driven by a single monotonic uptime clock so rotation and shape morphs are strictly
     * continuous across boundaries and stay phase-locked across grid refreshes.
     */
    static final class ExpressiveLoadingView extends View {
        private static final double STEP_MS = 700.0;
        private static final PathInterpolator MORPH_EASING = new PathInterpolator(0.2f, 0f, 0f, 1f);
        private static volatile Morph[] morphSequence;

        private final Path rawPath = new Path();
        private final Path drawPath = new Path();
        private final Matrix matrix = new Matrix();
        private final Paint containerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint indicatorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int indicatorSizePx;
        private int containerSizePx;
        private boolean hasContainer;

        ExpressiveLoadingView(Context context, int indicatorSizePx, int containerSizePx,
                              int indicatorColor, int containerColor) {
            super(context);
            this.indicatorSizePx = indicatorSizePx;
            this.containerSizePx = Math.max(indicatorSizePx, containerSizePx);
            this.hasContainer = containerColor != Color.TRANSPARENT;
            containerPaint.setStyle(Paint.Style.FILL);
            containerPaint.setColor(containerColor);
            indicatorPaint.setStyle(Paint.Style.FILL);
            indicatorPaint.setColor(indicatorColor);
        }

        private static Morph[] morphs() {
            Morph[] cached = morphSequence;
            if (cached != null) return cached;
            synchronized (ExpressiveLoadingView.class) {
                cached = morphSequence;
                if (cached == null) {
                    RectF bounds = new RectF(-1f, -1f, 1f, 1f);
                    RoundedPolygon[] seq = {
                            MaterialShapes.normalize(MaterialShapes.SOFT_BURST, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.COOKIE_9, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.PENTAGON, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.PILL, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.SUNNY, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.COOKIE_4, true, bounds),
                            MaterialShapes.normalize(MaterialShapes.OVAL, true, bounds),
                    };
                    cached = new Morph[seq.length];
                    for (int i = 0; i < seq.length; i++) {
                        cached[i] = new Morph(seq[i], seq[(i + 1) % seq.length]);
                    }
                    morphSequence = cached;
                }
                return cached;
            }
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int size = containerSizePx;
            setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h / 2f;
            if (hasContainer) {
                float r = Math.min(w, h) / 2f;
                canvas.drawCircle(cx, cy, r, containerPaint);
            }
            Morph[] seq = morphs();
            boolean animate = android.animation.ValueAnimator.areAnimatorsEnabled();
            int morphIdx = 0;
            float morphT = 0f;
            float rotation = 0f;
            if (animate) {
                long now = SystemClock.uptimeMillis();
                double totalSteps = now / STEP_MS;
                long stepIndex = (long) Math.floor(totalSteps);
                morphIdx = (int) Math.floorMod(stepIndex, seq.length);
                float frac = (float) (totalSteps - stepIndex);
                float morphRaw = Math.min(1f, frac / 0.80f);
                morphT = MORPH_EASING.getInterpolation(morphRaw);
                rotation = ((stepIndex % 360L) * 120f + frac * 45f + morphT * 75f) % 360f;
            }

            rawPath.rewind();
            Shapes_androidKt.toPath(seq[morphIdx], morphT, rawPath);
            float radius = Math.min(indicatorSizePx, Math.min(w, h)) / 2f;
            matrix.reset();
            matrix.postScale(radius, radius);
            matrix.postRotate(rotation);
            matrix.postTranslate(cx, cy);
            rawPath.transform(matrix, drawPath);
            canvas.drawPath(drawPath, indicatorPaint);

            if (animate && isAttachedToWindow() && getVisibility() == VISIBLE && isShown()) {
                postInvalidateOnAnimation();
            }
        }

        @Override protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE && isAttachedToWindow()) postInvalidateOnAnimation();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (getVisibility() == VISIBLE) postInvalidateOnAnimation();
        }
    }
}
