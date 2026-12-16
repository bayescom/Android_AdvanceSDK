package com.advance.inspection;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Keep;

import com.advance.upload.AdvanceImageUploadCallBack;
import com.advance.upload.AdvanceImageUploadConfig;
import com.advance.upload.AdvanceImageUploadItem;
import com.advance.upload.AdvanceImageUploadResult;
import com.advance.upload.AdvanceImageUploader;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.itf.BYBaseCallBack;
import com.bayes.sdk.basic.util.BYCatch;
import com.bayes.sdk.basic.util.BYThreadPoolUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 视频类素材巡检会话：曝光后每 2s 截一帧、最多 3 帧；广告关闭/销毁时停止后续帧并上报已截帧。
 * <p>
 * 设计要点：
 * - 一个会话 = 一个 sample_id（协议幂等键），3 帧共用，frame_index 区分；上传后 3 个 url 合并进
 * 同一个样本的 image_urls 数组（符合"一个样本一个 id + image_urls 是集合"的协议）。
 * - 是否视频以取帧时视图树里有无播放器组件（SurfaceView/TextureView）为准：
 * 首帧若有播放器 → 续截第 2/3 帧；若无 → 按图片广告处理，本帧直接上报。
 * - 首帧失败也继续等第 2/3 帧（窗口可能尚未就绪），仅记日志。
 * - 终止信号：广告位关闭回调 / {@link com.advance.AdvanceBaseAdspot#destroy()}，统一走
 * {@link #onAdClosed(String)}；会话内部以 stopped 标记保证终态唯一。
 */
@Keep
public final class AdvanceMaterialInspectionVideoSession {

    private static final String TAG = "[AdvMaterialVideoSession] ";
    private static final long FRAME_INTERVAL_MS = 2000L;
    private static final int MAX_FRAMES = 3;

    /**
     * 按 requestId 索引活跃会话，供广告位关闭回调终止。
     */
    private static final Map<String, AdvanceMaterialInspectionVideoSession> ACTIVE =
            new HashMap<String, AdvanceMaterialInspectionVideoSession>();

    private final Context appContext;
    private final AdvanceMaterialInspectionSnapshot snapshot;
    private final Object hostActivity;
    /**
     * 一个会话一个 sample_id（协议幂等键），所有帧共用
     */
    private final String sampleId = UUID.randomUUID().toString();
    /**
     * 已通过质量/去重的 JPEG 帧（按 frame_index 顺序）
     */
    private final List<byte[]> frames = new ArrayList<byte[]>();
    /**
     * 与 frames 对齐：每帧在其会话中的原始序号（0/1/2），上报为 frame_index 数组
     */
    private final List<Integer> frameIndexes = new ArrayList<Integer>();
    /**
     * 本会话已保留帧的 pHash（仅会话内帧间去重，不写全局已上报指纹库）
     */
    private final List<Long> sessionHashes = new ArrayList<Long>();
    private final Handler main = new Handler(Looper.getMainLooper());

    private int framesDone = 0;      // 已尝试的帧数（含失败）
    private int pendingProcess = 0;  // 后台压缩中的帧数（>0 时不能上报，避免丢帧）
    private boolean lastFrameScheduled;// 已决定不再截后续帧（截满/非视频/被终止）
    private boolean videoConfirmed;  // 视图树里是否检出播放器组件
    private volatile boolean stopped;
    private volatile boolean reported;

    private AdvanceMaterialInspectionVideoSession(Context context,
                                                  AdvanceMaterialInspectionSnapshot snapshot,
                                                  Object hostActivity) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.snapshot = snapshot;
        this.hostActivity = hostActivity;
    }

    /**
     * 启动视频巡检会话。采样命中后由 Trigger 调用。
     * 若同 requestId 已有活跃会话则忽略（避免重复曝光串帧）。
     */
    static void start(Context context, AdvanceMaterialInspectionSnapshot snapshot, Object hostActivity) {
        if (snapshot == null) {
            return;
        }
        try {
            synchronized (ACTIVE) {
                if (ACTIVE.containsKey(snapshot.requestId)) {
                    LogUtil.devDebug(TAG + "skip: already active, reqId=" + snapshot.requestId);
                    return;
                }
                AdvanceMaterialInspectionVideoSession session =
                        new AdvanceMaterialInspectionVideoSession(context, snapshot, hostActivity);
                ACTIVE.put(snapshot.requestId, session);
                LogUtil.devDebug(TAG + "start: sample=" + session.sampleId
                        + ", reqId=" + snapshot.requestId + ", adType=" + snapshot.adType);
                session.captureNext();
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 广告关闭/销毁：停止后续帧，立即上报已截帧。
     */
    public static void onAdClosed(String requestId) {
        try {
            if (requestId == null) {
                return;
            }
            AdvanceMaterialInspectionVideoSession session;
            synchronized (ACTIVE) {
                session = ACTIVE.remove(requestId);
            }
            if (session != null) {
                LogUtil.devDebug(TAG + "ad closed: reqId=" + requestId + ", sample=" + session.sampleId);
                session.stopped = true;
                session.lastFrameScheduled = true;
                session.tryFinish(); // 等后台在途压缩完成后再上报，避免丢帧
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 全量终止（SDK destroy 兜底）：停止所有活跃会话并上报已截帧。
     */
    public static void onDestroyAll() {
        try {
            List<AdvanceMaterialInspectionVideoSession> all;
            synchronized (ACTIVE) {
                all = new ArrayList<AdvanceMaterialInspectionVideoSession>(ACTIVE.values());
                ACTIVE.clear();
            }
            for (AdvanceMaterialInspectionVideoSession s : all) {
                s.stopped = true;
                s.lastFrameScheduled = true;
                s.tryFinish(); // 等在途压缩完成后上报
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 截下一帧（首帧立即，后续由定时器 2s 触发）。
     */
    private void captureNext() {
        if (stopped || framesDone >= MAX_FRAMES) {
            lastFrameScheduled = true;
            tryFinish();
            return;
        }
        final int frameIndex = framesDone;
        AdvanceMaterialInspectionSession.captureOneFrame(snapshot, hostActivity,
                new AdvanceMaterialInspectionSession.FrameCallback() {
                    @Override
                    public void onFrame(final Bitmap bitmap, final String layers, final String reason) {
                        // 首帧确定是否视频（有播放器组件）；无播放器按图片广告，本帧后上报
                        if (frameIndex == 0) {
                            videoConfirmed = layers != null && layers.startsWith("has_");
                            LogUtil.devDebug(TAG + "frame0 layers=" + layers
                                    + ", videoConfirmed=" + videoConfirmed + ", sample=" + sampleId);
                        }
                        framesDone++;
                        if (bitmap != null) {
                            pendingProcess++;
                            // 后台：压缩 / 质量 / pHash 去重（与单帧路径同口径）
                            BYThreadPoolUtil.execute(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        AdvanceMaterialCapture.Result processed =
                                                AdvanceMaterialCapture.process(bitmap);
                                        String skipReason = processed.ok() ? null : processed.skipReason;
                                        if (skipReason == null
                                                && AdvanceMaterialInspectionGlobal.dedup()
                                                .isSimilarBytes(processed.jpeg)) {
                                            skipReason = "phash_similar_history"; // 与历史已上报图相似
                                        }
                                        // 会话内帧间去重：与本会话已保留帧比（不写全局库），
                                        // 解决"激励弹窗暂停视频导致 3 帧全相同"仍重复上传的问题
                                        if (skipReason == null) {
                                            long hash = AdvanceMaterialInspectionDeduplicator.phash(bitmap);
                                            synchronized (frames) {
                                                if (AdvanceMaterialInspectionDeduplicator.isSimilarToHashes(
                                                        hash, sessionHashes)) {
                                                    skipReason = "phash_similar_in_session";
                                                } else {
                                                    if (hash != Long.MIN_VALUE) {
                                                        sessionHashes.add(hash);
                                                    }
                                                    frames.add(processed.jpeg);
                                                    frameIndexes.add(frameIndex);
                                                }
                                            }
                                        }
                                        if (skipReason == null) {
                                            LogUtil.devDebug(TAG + "frame " + frameIndex + " kept: sample="
                                                    + sampleId + ", jpeg=" + processed.jpeg.length + "B");
                                        } else {
                                            LogUtil.devDebug(TAG + "frame " + frameIndex + " skipped: sample="
                                                    + sampleId + ", reason=" + skipReason);
                                        }
                                    } catch (Throwable e) {
                                        BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                                    } finally {
                                        if (bitmap != null && !bitmap.isRecycled()) {
                                            bitmap.recycle();
                                        }
                                        // 回主线程递减 pending 并尝试收尾（避免丢帧）
                                        main.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                pendingProcess--;
                                                tryFinish();
                                            }
                                        });
                                    }
                                }
                            });
                        } else {
                            // 首帧失败也继续等第 2/3 帧，仅记日志
                            LogUtil.devDebug(TAG + "frame " + frameIndex + " no bitmap: sample="
                                    + sampleId + ", reason=" + reason);
                        }

                        if (stopped) {
                            return;
                        }
                        // 非视频（无播放器）→ 图片广告兜底：本帧后上报（等后台压缩完成）
                        if (frameIndex == 0 && !videoConfirmed) {
                            LogUtil.devDebug(TAG + "no player component, treat as image ad: sample=" + sampleId);
                            lastFrameScheduled = true;
                            tryFinish();
                            return;
                        }
                        if (framesDone < MAX_FRAMES) {
                            main.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    captureNext();
                                }
                            }, FRAME_INTERVAL_MS);
                        } else {
                            lastFrameScheduled = true;
                            tryFinish();
                        }
                    }
                });
    }

    /**
     * 所有帧已决定不再续截、且后台压缩全部完成后，才真正上报。
     */
    private void tryFinish() {
        if (reported || !lastFrameScheduled || pendingProcess > 0) {
            return;
        }
        finishAndReport();
    }

    /**
     * 上报已截帧：批量上传拿 url → 一个样本 meta（image_urls 多图 + frame_count）→ 入队 → flush。
     */
    private void finishAndReport() {
        if (reported) {
            return;
        }
        reported = true;
        synchronized (ACTIVE) {
            ACTIVE.remove(snapshot.requestId);
        }
        final byte[][] toUpload;
        synchronized (frames) {
            if (frames.isEmpty()) {
                LogUtil.devDebug(TAG + "all frames failed, nothing to report: sample=" + sampleId);
                return;
            }
            toUpload = new byte[frames.size()][];
            for (int i = 0; i < frames.size(); i++) {
                toUpload[i] = frames.get(i);
            }
        }
        try {
            List<AdvanceImageUploadItem> items = new ArrayList<AdvanceImageUploadItem>();
            for (int i = 0; i < toUpload.length; i++) {
                items.add(AdvanceImageUploadItem.fromBytes(toUpload[i], sampleId + "_" + i + ".jpg"));
            }
            LogUtil.devDebug(TAG + "report: sample=" + sampleId + ", frames=" + toUpload.length
                    + ", videoConfirmed=" + videoConfirmed);
            AdvanceImageUploader.upload(appContext, items, new AdvanceImageUploadConfig(),
                    new AdvanceImageUploadCallBack() {
                        @Override
                        public void onSuccess(AdvanceImageUploadResult result) {
                            try {
                                List<String> urls = result != null ? result.urls : null;
                                JSONArray arr = new JSONArray();
                                if (urls != null) {
                                    for (String u : urls) {
                                        arr.put(u);
                                    }
                                }
                                if (arr.length() == 0) {
                                    LogUtil.devDebug(TAG + "upload no urls, drop: sample=" + sampleId);
                                    return;
                                }
                                // frame_index 与成功的 url 顺序对齐：优先用 itemResults 的成功下标，
                                // 否则（全成功/未映射）按 frames 原始顺序取前 arr.length() 个
                                JSONArray idxArr = new JSONArray();
                                List<Integer> savedIndexes;
                                synchronized (frames) {
                                    savedIndexes = new ArrayList<Integer>(frameIndexes);
                                }
                                List<AdvanceImageUploadResult.ItemResult> items =
                                        result == null ? null : result.itemResults;
                                if (items != null && !items.isEmpty()) {
                                    for (AdvanceImageUploadResult.ItemResult ir : items) {
                                        if (ir != null && ir.success && ir.index < savedIndexes.size()) {
                                            idxArr.put(savedIndexes.get(ir.index));
                                        }
                                    }
                                }
                                if (idxArr.length() != arr.length()) {
                                    idxArr = new JSONArray();
                                    for (int i = 0; i < arr.length() && i < savedIndexes.size(); i++) {
                                        idxArr.put(savedIndexes.get(i));
                                    }
                                }
                                JSONObject meta = AdvanceMaterialInspectionSession.buildMeta(
                                        sampleId, snapshot, null);
                                meta.put("image_urls", arr);
//                                meta.put("frame_index", idxArr);
//                                meta.put("frame_count", arr.length());
//                                meta.put("capture_mode", videoConfirmed ? "video_multi_frame" : "image_single_frame");
                                AdvanceMaterialInspectionSession.enqueueRecord(appContext, sampleId, null, meta);
                                // 注册已上传帧的 pHash 到全局库：视频多帧走的是纯链接记录（jpeg=null），
                                // Reporter 的 sdk_audit 成功回调里 registerFromBytes(r.jpeg) 拿到的是 null，
                                // 若不在这里注册，下次相同素材的 isSimilarBytes() 比对库中根本没有本样本。
                                int registered = registerUploadedHashes(result, items);
                                LogUtil.devDebug(TAG + "reported: sample=" + sampleId + ", urls=" + arr.length()
                                        + ", phashRegistered=" + registered);
                            } catch (Throwable e) {
                                BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                            }
                        }

                        @Override
                        public void onFailed(int code, String reason) {
                            LogUtil.devDebug(TAG + "upload failed: sample=" + sampleId
                                    + ", code=" + code + ", reason=" + reason);
                        }
                    });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 把成功上传的帧 pHash 注册进全局去重库（同进程内有效）。
     * 优先按 itemResults 成功下标注册对应 jpeg；itemResults 不可用时（视为全成功）按 toUpload 顺序全注册。
     *
     * @return 实际注册张数
     */
    private int registerUploadedHashes(AdvanceImageUploadResult result,
                                       List<AdvanceImageUploadResult.ItemResult> itemResults) {
        int registered = 0;
        try {
            byte[][] uploadBytes;
            synchronized (frames) {
                uploadBytes = new byte[frames.size()][];
                for (int i = 0; i < frames.size(); i++) {
                    uploadBytes[i] = frames.get(i);
                }
            }
            if (itemResults != null && !itemResults.isEmpty()) {
                for (AdvanceImageUploadResult.ItemResult ir : itemResults) {
                    if (ir != null && ir.success && ir.index >= 0 && ir.index < uploadBytes.length) {
                        AdvanceMaterialInspectionGlobal.dedup().registerFromBytes(uploadBytes[ir.index]);
                        registered++;
                    }
                }
            } else {
                int all = result == null ? uploadBytes.length
                        : Math.min(uploadBytes.length, result.successCount > 0 ? result.successCount : uploadBytes.length);
                for (int i = 0; i < all; i++) {
                    AdvanceMaterialInspectionGlobal.dedup().registerFromBytes(uploadBytes[i]);
                    registered++;
                }
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
        return registered;
    }
}
