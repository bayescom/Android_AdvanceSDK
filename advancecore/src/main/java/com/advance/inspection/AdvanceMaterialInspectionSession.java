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
    /** 解析取图视图时确定的所属 Activity（供 PixelCopy 用，避免从 view 反查失败） */
    private Activity captureActivity;
    /** 取图视图解析失败的具体原因（current_null / current_is_host / window_null），仅诊断用 */
    private String captureFailReason;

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

            // 主线程解析视图 + 异步取图（PixelCopy 保证视频画面）
            BYThreadUtil.switchMainThread(new BYBaseCallBack() {
                @Override
                public void call() {
                    try {
                        if (ended) {
                            return;
                        }
                        final View target = resolveCaptureView();
                        if (target == null) {
                            LogUtil.devDebug(TAG + "skip: view_unavailable, sample=" + sampleId
                                    + ", adType=" + snapshot.adType
                                    + ", why=" + captureFailReason
                                    + ", current=" + describeCurrentActivity()
                                    + ", host=" + describeActivity(hostActivity)
                                    + ", stack=" + describeActivityStack()
                                    + ", hostState=" + describeHostState()
                                    + ", hostTree=" + describeHostTree());
                            return;
                        }
                        LogUtil.devDebug(TAG + "view resolved: sample=" + sampleId
                                + ", view=" + target.getClass().getSimpleName()
                                + ", size=" + target.getWidth() + "x" + target.getHeight()
                                + ", layers=" + AdvanceMaterialCapture.describeVideoLayers(target));
                        AdvanceMaterialCapture.captureAsync(captureActivity, target,
                                new AdvanceMaterialCapture.CaptureCallback() {
                                    @Override
                                    public void onCaptured(Bitmap bitmap, String reason) {
                                        if (ended) {
                                            if (bitmap != null && !bitmap.isRecycled()) {
                                                bitmap.recycle();
                                            }
                                            return;
                                        }
                                        if (bitmap == null) {
                                            LogUtil.devDebug(TAG + "session end (no bitmap): sample="
                                                    + sampleId + ", reason=" + reason);
                                            return;
                                        }
                                        LogUtil.devDebug(TAG + "captured: sample=" + sampleId
                                                + ", bitmap=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                                                + (reason != null ? ", note=" + reason : ""));
                                        processAndEnqueueAsync(sampleId, bitmap);
                                    }
                                });
                    } catch (Throwable e) {
                        BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                    }
                }
            });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /** 后台：压缩 / 质量 / 去重 / 入队。 */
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

    /** 按广告类型解析取图视图（主线程），同时记录所属 Activity 供 PixelCopy 使用。 */
    private View resolveCaptureView() {
        if (snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.INTERSTITIAL
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.REWARD_VIDEO
                || snapshot.adType == AdvanceMaterialInspectionSnapshot.AdType.FULL_SCREEN_VIDEO) {
            // 独立 Activity：取当前广告 Activity 的 decorView（须不是宿主）
            Activity current = ActivityTracker.getInstance().getCurrentActivity();
            if (current == null) {
                captureFailReason = "current_null";
                return null;
            }
            if (current == hostActivity) {
                captureFailReason = "current_is_host";
                return null;
            }
            captureActivity = current;
            Window w = current.getWindow();
            if (w == null) {
                captureFailReason = "window_null";
                return null;
            }
            return w.getDecorView();
        }
        // 开屏/信息流/banner：由调用方在快照里传入的 captureView（弱引用在此简化为直接引用，会话短生命周期）
        View v = snapshot.captureView;
        captureActivity = v == null ? null : AdvanceUtil.getActivityFromView(v);
        return v;
    }

    /** 诊断：当前 ActivityTracker 记录的 Activity 类名（排查 view_unavailable 用）。 */
    private static String describeCurrentActivity() {
        try {
            Activity a = ActivityTracker.getInstance().getCurrentActivity();
            return a == null ? "null" : a.getClass().getSimpleName();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "err";
        }
    }

    /** 诊断：宿主 Activity 类名。 */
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

    /** 子 View 是否近似占满父节点（用于判断是否有全屏覆盖层）。 */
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
//            if (processed != null) {
//                meta.put("capture_stage", "screenshot");
//                meta.put("width", processed.width);
//                meta.put("height", processed.height);
//                meta.put("black_white_ratio", processed.blackWhiteRatio);
//            } else {
//                meta.put("capture_stage", "source_url");
//            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
        return meta;
    }

    private void enqueueAndMaybeReport(String sampleId, byte[] jpeg, JSONObject meta) {
        AdvanceMaterialInspectionQueue queue = AdvanceMaterialInspectionGlobal.queue(appContext);
        AdvanceMaterialInspectionQueue.Record r = queue.enqueue(sampleId, jpeg, meta);
        LogUtil.devDebug(TAG + (r != null ? "enqueued: sample=" : "enqueue failed: sample=")
                + sampleId + ", queueCount=" + queue.count()
                + (jpeg != null ? ", jpeg=" + jpeg.length + "B" : ", source=url"));
        if (r != null) {
            flush();
        }
    }

    /** 触发上报（批量取队列全部待上报）。 */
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
