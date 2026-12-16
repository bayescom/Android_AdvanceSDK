package com.advance.inspection;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Keep;

import com.advance.utils.ActivityTracker;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;

import java.util.HashSet;
import java.util.Set;

/**
 * 素材巡检触发器：真实曝光时调用，负责采样决策、曝光去重、延迟调度。
 * <p>
 * 设计要点：
 * - 只在 reportAdShow（真实曝光）里调用，show/加载成功/预加载/竞败缓存都不触发。
 * - 采样在曝光时冻结：hash(requestId) 稳定随机，重试不重抽（不引入 configVersion，Q6）。
 * - 曝光去重：同一 requestId + 渠道 + 时间窗内只触发一次，避免重复回调串图。
 * - 宿主 pause 不作为取消信号（插屏/激励会打开独立 Activity 使宿主 pause，见方案 §6.4）。
 */
@Keep
public final class AdvanceMaterialInspectionTrigger {

    private static final String TAG = "[AdvMaterialTrigger] ";
    private static final long DEDUP_WINDOW_MS = 3_000L;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final Set<String> sSeenKeys = new HashSet<>();
    private static long sLastCleanup = 0;

    private AdvanceMaterialInspectionTrigger() {
    }

    /**
     * 真实曝光时调用。snapshot 已在调用方冻结；hostActivity 用于排除宿主页。
     */
    public static void onExposed(final Context context,
                                 final AdvanceMaterialInspectionSnapshot snapshot,
                                 final Object hostActivity) {
        try {
            if (!AdvanceMaterialInspectionManager.isEnabled()) {
                LogUtil.devDebug(TAG + "exposure ignored: disabled");
                return;
            }
            if (snapshot == null) {
                LogUtil.devDebug(TAG + "exposure ignored: null snapshot");
                return;
            }
            LogUtil.devDebug(TAG + "exposure in: reqId=" + snapshot.requestId
                    + ", adType=" + snapshot.adType + ", placement=" + snapshot.placementId
                    + ", channel=" + snapshot.adnChannelId + ", fromCache=" + snapshot.fromCache);
            // 曝光去重
            String key = snapshot.requestId + "|" + snapshot.adnChannelId;
            synchronized (sSeenKeys) {
                long now = System.currentTimeMillis();
                if (now - sLastCleanup > DEDUP_WINDOW_MS * 2) {
                    sSeenKeys.clear();
                    sLastCleanup = now;
                }
                if (sSeenKeys.contains(key)) {
                    LogUtil.devDebug(TAG + "skip: duplicate exposure, reqId=" + snapshot.requestId);
                    return;
                }
                sSeenKeys.add(key);
            }
            // 采样：hash(requestId) 归一化到 [0,1)，< 采样率则命中；稳定不重抽
            float rate = AdvanceMaterialInspectionManager.getExposureSampleRate();
            float hit = stableRandom(snapshot.requestId);
            if (rate <= 0f || hit >= rate) {
                LogUtil.devDebug(TAG + "skip: not sampled, reqId=" + snapshot.requestId
                        + ", hit=" + String.format(java.util.Locale.US, "%.4f", hit)
                        + ", rate=" + String.format(java.util.Locale.US, "%.4f", rate));
                return;
            }

            final long delay = AdvanceMaterialInspectionManager.getCaptureDelayMs();
            LogUtil.devDebug(TAG + "sampled: reqId=" + snapshot.requestId
                    + ", hit=" + String.format(java.util.Locale.US, "%.4f", hit)
                    + ", rate=" + String.format(java.util.Locale.US, "%.4f", rate)
                    + ", delay=" + delay + "ms");
            MAIN_HANDLER.postDelayed(new Runnable() {
                @Override
                public void run() {
                    LogUtil.devDebug(TAG + "delay elapsed, start session: reqId=" + snapshot.requestId);
                    // 有 source-url 链接（自渲染非视频）：走单帧链接短路；
                    // 其余（含自渲染视频、开屏/信息流/激励等）统一走 VideoSession，
                    // 由首帧视图树的播放器组件判定是视频多帧还是图片单帧。
                    if (snapshot.sourceImageUrls != null && snapshot.sourceImageUrls.length() > 0) {
                        AdvanceMaterialInspectionSession.captureAndEnqueue(context, snapshot, hostActivity);
                    } else {
                        AdvanceMaterialInspectionVideoSession.start(context, snapshot, hostActivity);
                    }
                }
            }, delay);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 稳定伪随机：基于字符串 hash，同一 requestId 每次得到同样结果（0~1）。
     */
    private static float stableRandom(String s) {
        if (s == null || s.length() == 0) {
            return 1f;
        }
        int h = 0;
        for (int i = 0; i < s.length(); i++) {
            h = 31 * h + s.charAt(i);
        }
        h ^= (h >>> 16);
        return (h & 0x7FFFFFFF) / (float) Integer.MAX_VALUE;
    }
}
