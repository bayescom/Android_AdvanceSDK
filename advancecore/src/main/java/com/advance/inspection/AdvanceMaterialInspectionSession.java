package com.advance.inspection;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import androidx.annotation.Keep;

import com.advance.utils.ActivityTracker;
import com.advance.utils.AdvanceUtil;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.itf.BYBaseCallBack;
import com.bayes.sdk.basic.util.BYThreadPoolUtil;
import com.bayes.sdk.basic.util.BYThreadUtil;
import com.bayes.sdk.basic.util.BYCatch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.UUID;

/**
 * 巡检会话：延迟到点后取图 → 质量/去重 → 入队 → 触发上报。
 * <p>
 * 终态竞态：ended 标记保证"取消"与"异步完成"只接受一个终态。
 * 生命周期：宿主 Activity pause 不作为取消信号（插屏/激励独立 Activity 会触发宿主 pause，见 §6.4）；
 * 仅在取图瞬间校验广告 Activity 仍 resumed。
 */
@Keep
public final class AdvanceMaterialInspectionSession {

    private static final String TAG = "[AdvMaterialSession] ";

    private final Context appContext;
    private final AdvanceMaterialInspectionSnapshot snapshot;
    private final Object hostActivity;
    private volatile boolean ended;

    private AdvanceMaterialInspectionSession(Context context,
                                             AdvanceMaterialInspectionSnapshot snapshot,
                                             Object hostActivity) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.snapshot = snapshot;
        this.hostActivity = hostActivity;
    }

    static void captureAndEnqueue(Context context,
                                  AdvanceMaterialInspectionSnapshot snapshot,
                                  Object hostActivity) {
        AdvanceMaterialInspectionSession session =
                new AdvanceMaterialInspectionSession(context, snapshot, hostActivity);
        session.run();
    }

    /**
     * 单帧取图结果回调（主线程）。bitmap 为 null 时 reason 说明原因；layers 为视图树视频层判定。
     */
    public interface FrameCallback {
        void onFrame(Bitmap bitmap, String layers, String reason);
    }

    /**
     * 复用能力：主线程解析视图 + 异步取图，回调带回视频层判定。
     * 单帧路径（{@link #run()}）与多帧路径（VideoSession）共用本方法，保证取图逻辑唯一。
     */
    static void captureOneFrame(final AdvanceMaterialInspectionSnapshot snapshot,
                                final Object hostActivity, final FrameCallback callback) {
        BYThreadUtil.switchMainThread(new BYBaseCallBack() {
            @Override
            public void call() {
                View target = resolveViewForCapture(snapshot, hostActivity);
                if (target == null) {
                    callback.onFrame(null, "", "view_unavailable");
                    return;
                }
                final String layers = AdvanceMaterialCapture.describeVideoLayers(target);
                final Activity activity = resolveCaptureActivity(snapshot, hostActivity, target);
                AdvanceMaterialCapture.captureAsync(activity, target,
                        new AdvanceMaterialCapture.CaptureCallback() {
                            @Override
                            public void onCaptured(Bitmap bitmap, String reason) {
                                callback.onFrame(bitmap, layers, reason);
                            }
                        });
            }
        });
    }

    /**
     * 静态视图解析（供 captureOneFrame 用），返回 null 表示拿不到。
     * 注：拿不到独立广告 Activity（如 Dialog/浮层形态，current 仍是宿主）时不兜底截宿主，
     * 否则会截到纯宿主页面产生假样本，宁可失败跳过。
     */
    private static View resolveViewForCapture(AdvanceMaterialInspectionSnapshot snapshot, Object hostActivity) {
        if (snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.INTERSTITIAL
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.REWARD_VIDEO
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.FULL_SCREEN_VIDEO) {
            Activity current = ActivityTracker.getInstance().getCurrentActivity();
            if (current == null || current == hostActivity) {
                return null;
            }
            Window w = current.getWindow();
            return w == null ? null : w.getDecorView();
        }
        return snapshot.captureView;
    }

    /**
     * 静态取图所属 Activity 解析。
     */
    private static Activity resolveCaptureActivity(AdvanceMaterialInspectionSnapshot snapshot,
                                                   Object hostActivity, View target) {
        if (snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.INTERSTITIAL
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.REWARD_VIDEO
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.FULL_SCREEN_VIDEO) {
            return ActivityTracker.getInstance().getCurrentActivity();
        }
        return AdvanceUtil.getActivityFromView(target);
    }

    private void run() {
        try {
            if (ended || appContext == null) {
                return;
            }
            final String sampleId = UUID.randomUUID().toString();
            LogUtil.devDebug(TAG + "session start: sample=" + sampleId
                    + ", reqId=" + snapshot.requestId + ", adType=" + snapshot.adType);

            // 自渲染素材链接短路：meta 里带 image_urls 则跳过截图
            if (snapshot.sourceImageUrls != null && snapshot.sourceImageUrls.length() > 0) {
                JSONArray urls = new JSONArray(snapshot.sourceImageUrls);
                LogUtil.devDebug(TAG + "source-url shortcut: sample=" + sampleId
                        + ", urls=" + urls.length() + " (skip capture/compress/upload_images)");
                JSONObject meta = buildMeta(sampleId, null);
                meta.put("image_urls", urls);
                enqueueAndMaybeReport(sampleId, null, meta);
                return;
            }

            // 主线程解析视图 + 异步取图（复用 captureOneFrame，PixelCopy 保证视频画面）
            captureOneFrame(snapshot, hostActivity, new FrameCallback() {
                @Override
                public void onFrame(Bitmap bitmap, String layers, String reason) {
                    if (ended) {
                        if (bitmap != null && !bitmap.isRecycled()) {
                            bitmap.recycle();
                        }
                        return;
                    }
                    if (bitmap == null) {
                        LogUtil.devDebug(TAG + "skip: view_unavailable, sample=" + sampleId
                                + ", why=" + reason + ", adType=" + snapshot.adType
                                + ", current=" + describeCurrentActivity()
                                + ", host=" + describeActivity(hostActivity)
                                + ", stack=" + describeActivityStack()
                                + ", hostState=" + describeHostState()
                                + ", hostTree=" + describeHostTree());
                        return;
                    }
                    LogUtil.devDebug(TAG + "captured: sample=" + sampleId
                            + ", bitmap=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                            + ", layers=" + layers
                            + (reason != null ? ", note=" + reason : ""));
                    processAndEnqueueAsync(sampleId, bitmap);
                }
            });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 后台：压缩 / 质量 / 去重 / 入队。
     */
    private void processAndEnqueueAsync(final String sampleId, final Bitmap captured) {
        try {
            BYThreadPoolUtil.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (ended) {
                            return;
                        }
                        AdvanceMaterialCapture.Result processed = AdvanceMaterialCapture.process(captured);
                        if (!processed.ok()) {
                            LogUtil.devDebug(TAG + "skip: " + processed.skipReason + ", sample=" + sampleId
                                    + ", bwRatio=" + String.format(java.util.Locale.US, "%.2f", processed.blackWhiteRatio));
                            return;
                        }
                        LogUtil.devDebug(TAG + "processed: sample=" + sampleId
                                + ", jpeg=" + processed.jpeg.length + "B"
                                + ", " + processed.width + "x" + processed.height
                                + ", bwRatio=" + String.format(java.util.Locale.US, "%.2f", processed.blackWhiteRatio)
                                + ", fingerprintCount=" + AdvanceMaterialInspectionGlobal.dedup().size());
                        // v0.3：pHash 高度相似不上报
                        if (AdvanceMaterialInspectionGlobal.dedup().isSimilarBytes(processed.jpeg)) {
                            LogUtil.devDebug(TAG + "skip: phash_similar, sample=" + sampleId
                                    + ", fingerprintCount=" + AdvanceMaterialInspectionGlobal.dedup().size());
                            return;
                        }
                        JSONObject meta = buildMeta(sampleId, processed);
                        enqueueAndMaybeReport(sampleId, processed.jpeg, meta);
                    } catch (Throwable e) {
                        BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                    } finally {
                        if (captured != null && !captured.isRecycled()) {
                            captured.recycle();
                        }
                    }
                }
            });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 诊断：当前 ActivityTracker 记录的 Activity 类名（排查 view_unavailable 用）。
     */
    private static String describeCurrentActivity() {
        try {
            Activity a = ActivityTracker.getInstance().getCurrentActivity();
            return a == null ? "null" : a.getClass().getSimpleName();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "err";
        }
    }

    /**
     * 诊断：宿主 Activity 类名。
     */
    private static String describeActivity(Object activity) {
        return activity == null ? "null" : activity.getClass().getSimpleName();
    }

    /**
     * 诊断：ActivityTracker 当前存活的 Activity 栈（onCreate 入栈、onDestroy 出栈）。
     * 用于判定激励/插屏的展示形态：
     * <ul>
     *   <li>栈里有 2 个及以上（宿主 + 广告页）→ 独立 Activity，取图失败属 currentActivity 时序问题；</li>
     *   <li>栈里只有宿主 → Dialog（独立 Window）或宿主内 View 覆盖，需结合 hostState 判断。</li>
     * </ul>
     */
    private static String describeActivityStack() {
        try {
            List<String> stack = ActivityTracker.getInstance().getActivityStack();
            if (stack == null || stack.isEmpty()) {
                return "[]";
            }
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < stack.size(); i++) {
                if (i > 0) {
                    sb.append(" > ");
                }
                sb.append(stack.get(i));
            }
            return sb.append("]").toString();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "err";
        }
    }

    /**
     * 诊断：宿主 decorView 结构，用于区分「View 覆盖」与「Dialog」。
     * <p>
     * 判读口径（正常 Activity 的 content 通常只有 1 个业务根 View）：
     * <ul>
     *   <li>contentChild &gt; 1，或某子 View 尺寸≈全屏且类名不像业务根布局
     *       → 广告是 addView 到宿主树里的 <b>View 覆盖</b>，截宿主有效；</li>
     *   <li>decorChild 与 contentChild 都正常（1/1），也无全屏额外子 View
     *       → 广告在独立 Window，即 <b>Dialog</b>，截宿主只有底层页面。</li>
     * </ul>
     * 只读探测，不改任何取图逻辑。
     */
    private String describeHostTree() {
        try {
            if (!(hostActivity instanceof Activity)) {
                return "host_not_activity";
            }
            Window w = ((Activity) hostActivity).getWindow();
            if (w == null || w.peekDecorView() == null) {
                return "no_decor";
            }
            View decor = w.peekDecorView();
            StringBuilder sb = new StringBuilder();
            sb.append("decorChild=").append(decor instanceof ViewGroup
                    ? ((ViewGroup) decor).getChildCount() : -1);
            sb.append(", decorSize=").append(decor.getWidth()).append('x').append(decor.getHeight());

            View content = ((Activity) hostActivity).findViewById(android.R.id.content);
            if (content instanceof ViewGroup) {
                ViewGroup cg = (ViewGroup) content;
                sb.append(", contentChild=").append(cg.getChildCount());
                // 列出 content 下各子 View：类名 + 尺寸 + 是否占满
                sb.append(", children=[");
                for (int i = 0; i < cg.getChildCount(); i++) {
                    if (i > 0) {
                        sb.append("; ");
                    }
                    View child = cg.getChildAt(i);
                    sb.append(child.getClass().getSimpleName())
                            .append(' ').append(child.getWidth()).append('x').append(child.getHeight())
                            .append(child.getVisibility() == View.VISIBLE ? "" : " inv")
                            .append(isFullScreen(child, decor) ? " FULL" : "");
                }
                sb.append(']');
            } else {
                sb.append(", content=none");
            }
            return sb.toString();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "err";
        }
    }

    /**
     * 子 View 是否近似占满父节点（用于判断是否有全屏覆盖层）。
     */
    private static boolean isFullScreen(View child, View parent) {
        try {
            int pw = parent.getWidth();
            int ph = parent.getHeight();
            if (pw <= 0 || ph <= 0) {
                return false;
            }
            return child.getWidth() >= pw * 0.9f && child.getHeight() >= ph * 0.9f;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return false;
        }
    }

    /**
     * 诊断：宿主 Activity 状态。宿主 isFinishing/isDestroyed 说明广告页（独立 Window）
     * 已把它挤掉；宿主仍存活则更可能是 Dialog 或 View 覆盖。
     */
    private String describeHostState() {
        try {
            if (!(hostActivity instanceof Activity)) {
                return "not_activity";
            }
            Activity host = (Activity) hostActivity;
            // isDestroyed() 为 API 17+，minSdk 14 需守卫
            boolean destroyed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1
                    && host.isDestroyed();
            return "finishing=" + host.isFinishing() + ", destroyed=" + destroyed;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "err";
        }
    }

    private JSONObject buildMeta(String sampleId, AdvanceMaterialCapture.Result processed) {
        return buildMeta(sampleId, snapshot, processed);
    }

    /**
     * 静态版 meta 构造（供 VideoSession 复用）。
     */
    static JSONObject buildMeta(String sampleId, AdvanceMaterialInspectionSnapshot snapshot,
                                AdvanceMaterialCapture.Result processed) {
        JSONObject meta = new JSONObject();
        try {
            meta.put("sample_id", sampleId);
            meta.put("appid", snapshot.appId);
            meta.put("sdk_version", snapshot.sdkVersion);
            meta.put("placement_id", snapshot.placementId);
            meta.put("adn_channel_id", snapshot.adnChannelId);
            meta.put("adn_source_id", snapshot.adnSourceId);
            meta.put("adn_adspot_id", snapshot.adnAdspotId);
            meta.put("request_id", snapshot.requestId);
            if (snapshot.fromCache && snapshot.cachedReqId != null && snapshot.cachedReqId.length() > 0) {
                meta.put("cached_reqid", snapshot.cachedReqId); // 非缓存省略字段（Q3）
            }
            meta.put("exposure_timestamp", snapshot.exposureTimestamp);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
        return meta;
    }

    private void enqueueAndMaybeReport(String sampleId, byte[] jpeg, JSONObject meta) {
        enqueueRecord(appContext, sampleId, jpeg, meta);
    }

    /**
     * 静态版入队（供 VideoSession 复用）。
     */
    static void enqueueRecord(Context appContext, String sampleId, byte[] jpeg, JSONObject meta) {
        try {
            if (appContext == null) {
                return;
            }
            AdvanceMaterialInspectionQueue queue = AdvanceMaterialInspectionGlobal.queue(appContext);
            AdvanceMaterialInspectionQueue.Record r = queue.enqueue(sampleId, jpeg, meta);
            LogUtil.devDebug(TAG + (r != null ? "enqueued: sample=" : "enqueue failed: sample=")
                    + sampleId + ", queueCount=" + queue.count()
                    + (jpeg != null ? ", jpeg=" + jpeg.length + "B" : ", source=url"));
            if (r != null) {
                flush();
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 触发上报（批量取队列全部待上报）。
     */
    static void flush() {
        try {
            Context ctx = AdvanceMaterialInspectionGlobal.appContext();
            if (ctx == null) {
                return;
            }
            List<AdvanceMaterialInspectionQueue.Record> pending =
                    AdvanceMaterialInspectionGlobal.queue(ctx).pending();
            if (pending.isEmpty()) {
                LogUtil.devDebug(TAG + "flush: queue empty, nothing to report");
                return;
            }
            LogUtil.devDebug(TAG + "flush: start, pending=" + pending.size()
                    + ", https=" + AdvanceMaterialInspectionGlobal.useHttps());
            AdvanceMaterialInspectionReporter.report(ctx,
                    AdvanceMaterialInspectionGlobal.queue(ctx),
                    AdvanceMaterialInspectionGlobal.dedup(),
                    pending,
                    AdvanceMaterialInspectionGlobal.useHttps());
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }
}
