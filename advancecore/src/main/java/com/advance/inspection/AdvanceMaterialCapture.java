package com.advance.inspection;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import androidx.annotation.Keep;

import com.advance.utils.AdvanceUtil;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;

import java.io.ByteArrayOutputStream;

/**
 * 素材采集：主线程取图 + 后台压缩/质量判定。
 * <p>
 * 取图分三条路径（视频区域黑屏的根因是 {@code SurfaceView} 不在 View 绘制链上）：
 * <ol>
 *   <li>API≥26 且有宿主/广告 Activity 的 Window：{@link PixelCopy#request(Window, Rect, Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler)}
 *       直接拷合成层，SurfaceView 视频画面也能取到；</li>
 *   <li>API≥24 且能找到 SurfaceView：对其 Surface 做 PixelCopy；</li>
 *   <li>兜底：{@link View#draw(Canvas)}（TextureView 有效，SurfaceView 会黑）。</li>
 * </ol>
 * 只做"从 View 到合格 JPEG 字节"这一段，不含会话、生命周期、上报。
 */
@Keep
public final class AdvanceMaterialCapture {

    private static final String TAG = "[AdvMaterialCapture] ";
    private static final int MAX_SIDE_PX = 1280;
    private static final int TARGET_BYTES = 200 * 1024;
    private static final float BLACK_WHITE_RATIO_LIMIT = 0.95f;
    private static final int MIN_SIDE_PX = 64;
    private static final long PIXELCOPY_TIMEOUT_MS = 1500L;

    private AdvanceMaterialCapture() {
    }

    /**
     * 采集结果
     */
    public static final class Result {
        public byte[] jpeg;
        public int width;
        public int height;
        public float blackWhiteRatio;
        public String skipReason;

        public boolean ok() {
            return skipReason == null && jpeg != null && jpeg.length > 0;
        }
    }

    /**
     * 异步取图回调（主线程回调）。bitmap 为 null 时 reason 说明原因。
     */
    public interface CaptureCallback {
        void onCaptured(Bitmap bitmap, String reason);
    }

    /**
     * 异步取图：必须在主线程调用。取图优先级：
     * <ol>
     *   <li>API≥26 且有 Window：{@link PixelCopy} 拷窗口合成层（SurfaceView 视频可见）；</li>
     *   <li>{@link TextureView#getBitmap()}（视频纹理在 View 树内，可拿到帧，兼容低版本）；</li>
     *   <li>同步 {@link View#draw(Canvas)}（仅静态画面可靠，SurfaceView 会黑）。</li>
     * </ol>
     *
     * @param activity 目标视图所属 Activity；调用方已知时直接传入，避免从 view 反查失败拿不到 Window
     */
    public static void captureAsync(final Activity activity, final View view,
                                    final CaptureCallback callback) {
        try {
            if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
                callback.onCaptured(null, "view_invalid");
                return;
            }
            Window window = resolveWindow(activity, view);
            LogUtil.devDebug(TAG + "captureAsync: window=" + (window != null)
                    + ", sdk=" + Build.VERSION.SDK_INT + ", layers=" + describeVideoLayers(view));
            if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int[] loc = new int[2];
                view.getLocationInWindow(loc);
                int w = view.getWidth();
                int h = view.getHeight();
                if (w > 0 && h > 0) {
                    final Bitmap target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Rect srcRect = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
                    final boolean[] settled = new boolean[1];
                    // 超时保护：PixelCopy 在窗口未就绪时可能长时间不回调
                    final Runnable timeout = new Runnable() {
                        @Override
                        public void run() {
                            if (!settled[0]) {
                                settled[0] = true;
                                LogUtil.devDebug(TAG + "pixelcopy timeout, fallback texture/draw");
                                target.recycle();
                                fallbackCapture(view, callback, "pixelcopy_timeout");
                            }
                        }
                    };
                    new Handler(Looper.getMainLooper()).postDelayed(timeout, PIXELCOPY_TIMEOUT_MS);
                    PixelCopy.request(window, srcRect, target,
                            new PixelCopy.OnPixelCopyFinishedListener() {
                                @Override
                                public void onPixelCopyFinished(int copyResult) {
                                    if (settled[0]) {
                                        return;
                                    }
                                    settled[0] = true;
                                    if (copyResult == PixelCopy.SUCCESS) {
                                        LogUtil.devDebug(TAG + "pixelcopy ok: " + target.getWidth() + "x" + target.getHeight());
                                        callback.onCaptured(target, null);
                                    } else {
                                        LogUtil.devDebug(TAG + "pixelcopy failed code=" + copyResult + ", fallback texture/draw");
                                        target.recycle();
                                        fallbackCapture(view, callback, "pixelcopy_failed_" + copyResult);
                                    }
                                }
                            }, new Handler(Looper.getMainLooper()));
                    return;
                }
            }
            // 无 Window 或 API < 26：先试 TextureView 取帧，再降级 draw
            fallbackCapture(view, callback, window == null ? "no_window" : "api_low");
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            callback.onCaptured(null, "capture_exception");
        }
    }

    /**
     * 降级：优先 TextureView.getBitmap() 取视频帧，失败再用 draw。
     */
    private static void fallbackCapture(View view, CaptureCallback callback, String reason) {
        try {
            TextureView tv = findTextureView(view);
            if (tv != null && tv.isAvailable()) {
                int w = tv.getWidth();
                int h = tv.getHeight();
                Bitmap frame = w > 0 && h > 0 ? tv.getBitmap(w, h) : tv.getBitmap();
                if (frame != null) {
                    LogUtil.devDebug(TAG + "textureview frame ok: " + frame.getWidth() + "x" + frame.getHeight()
                            + ", reason=" + reason);
                    callback.onCaptured(frame, "textureview_" + reason);
                    return;
                }
            }
            Bitmap bmp = snapshot(view);
            callback.onCaptured(bmp, bmp == null ? "draw_failed" : ("draw_" + reason));
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            callback.onCaptured(null, "fallback_exception");
        }
    }

    /**
     * 解析 Window：优先调用方传入的 Activity，其次从 view 的 context 反查。
     */
    private static Window resolveWindow(Activity activity, View view) {
        try {
            Activity act = activity;
            if (act == null) {
                act = AdvanceUtil.getActivityFromView(view);
            }
            return act == null ? null : act.getWindow();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return null;
        }
    }

    private static TextureView findTextureView(View v) {
        if (v instanceof TextureView) {
            return (TextureView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextureView found = findTextureView(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * 诊断用：视图树里是否含 SurfaceView / TextureView（决定 draw 是否可能黑）。
     */
    public static String describeVideoLayers(View v) {
        try {
            boolean hasSurface = containsType(v, SurfaceView.class);
            boolean hasTexture = containsType(v, TextureView.class);
            if (hasSurface) {
                return "has_surfaceview";
            }
            if (hasTexture) {
                return "has_textureview";
            }
            return "no_video_layer";
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "unknown";
        }
    }

    private static boolean containsType(View v, Class<?> clazz) {
        if (v == null) {
            return false;
        }
        if (clazz.isInstance(v)) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsType(g.getChildAt(i), clazz)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 主线程同步截图。调用方必须在主线程调用本方法。
     * 返回的 Bitmap 交由后台线程做 {@link #process(Bitmap)}。
     */
    public static Bitmap snapshot(View view) {
        try {
            if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return null;
            }
            int w = view.getWidth();
            int h = view.getHeight();
            float scale = Math.min(1f, (float) MAX_SIDE_PX / Math.max(w, h));
            int bw = Math.max(1, (int) (w * scale));
            int bh = Math.max(1, (int) (h * scale));
            Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            if (scale != 1f) {
                canvas.scale(scale, scale);
            }
            view.draw(canvas);
            LogUtil.devDebug(TAG + "snapshot: " + w + "x" + h + " -> " + bw + "x" + bh
                    + ", scale=" + String.format(java.util.Locale.US, "%.2f", scale));
            return bmp;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return null;
        }
    }

    /**
     * 后台处理：质量判定 + 压缩 + 算 pHash 前置的字节产出。
     */
    public static Result process(Bitmap bmp) {
        Result result = new Result();
        try {
            if (bmp == null || bmp.isRecycled()) {
                result.skipReason = "bitmap_invalid";
                return result;
            }
            result.width = bmp.getWidth();
            result.height = bmp.getHeight();
            if (result.width < MIN_SIDE_PX || result.height < MIN_SIDE_PX) {
                result.skipReason = "too_small";
                return result;
            }

            result.blackWhiteRatio = calcBlackWhiteRatio(bmp);
            if (result.blackWhiteRatio >= BLACK_WHITE_RATIO_LIMIT) {
                // v0.3：黑白占比过高不上报，仅日志
                result.skipReason = "suspect_blank";
                return result;
            }

            long maxBytes = AdvanceMaterialInspectionManager.getImageMaxSizeBytes();
            result.jpeg = compressToLimit(bmp, TARGET_BYTES, maxBytes);
            if (result.jpeg == null) {
                result.skipReason = "compress_failed_or_oversize";
            } else {
                LogUtil.devDebug(TAG + "compressed: " + result.jpeg.length / 1024 + "KB"
                        + " (target=" + TARGET_BYTES / 1024 + "KB, hardMax=" + maxBytes / 1024 + "KB)");
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            result.skipReason = "process_exception";
        }
        return result;
    }

    /**
     * 循环降质逼近目标体积，超过硬上限则失败。
     */
    private static byte[] compressToLimit(Bitmap bmp, int targetBytes, long hardMaxBytes) {
        int[] qualities = {85, 75, 65, 55, 45, 35};
        ByteArrayOutputStream best = null;
        for (int q : qualities) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(4096, targetBytes));
            try {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)) {
                    continue;
                }
                if (bos.size() > hardMaxBytes) {
                    bos.close();
                    continue;
                }
                // 达到目标或已是最低质量，采用
                best = bos;
                if (bos.size() <= targetBytes || q == qualities[qualities.length - 1]) {
                    break;
                }
            } catch (Throwable e) {
                BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            }
        }
        if (best == null) {
            return null;
        }
        byte[] data = best.toByteArray();
        try {
            best.close();
        } catch (Throwable ignored) {
            BYCatch.onCaught(ignored, false, BYCatch.LEVEL_WARN);
        }
        return data;
    }

    /**
     * 统计接近纯黑或纯白的像素比例（采样步长 4 降低开销）。
     */
    private static float calcBlackWhiteRatio(Bitmap bmp) {
        int black = 0, white = 0, total = 0;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int step = 4;
        try {
            for (int y = 0; y < h; y += step) {
                for (int x = 0; x < w; x += step) {
                    int c = bmp.getPixel(x, y);
                    int r = (c >> 16) & 0xFF;
                    int g = (c >> 8) & 0xFF;
                    int b = c & 0xFF;
                    if (r <= 24 && g <= 24 && b <= 24) {
                        black++;
                    } else if (r >= 231 && g >= 231 && b >= 231) {
                        white++;
                    }
                    total++;
                }
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return 0f;
        }
        return total == 0 ? 0f : (float) (black + white) / total;
    }
}
