package com.advance.inspection;

import android.content.Context;

import androidx.annotation.Keep;

import com.advance.AdvanceSetting;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;

/**
 * 素材巡检全局持有层：appContext / 磁盘队列 / pHash 去重集合。
 */
@Keep
public final class AdvanceMaterialInspectionGlobal {

    private static Context sAppContext;
    private static volatile AdvanceMaterialInspectionQueue sQueue;
    private static final AdvanceMaterialInspectionDeduplicator sDedup =
            new AdvanceMaterialInspectionDeduplicator();

    private AdvanceMaterialInspectionGlobal() {
    }

    /**
     * SDK 初始化时调用一次。
     */
    public static synchronized void init(Context context) {
        if (context == null) {
            return;
        }
        sAppContext = context.getApplicationContext();
        sQueue = new AdvanceMaterialInspectionQueue(sAppContext);
        LogUtil.devDebug("[AdvMaterialGlobal] init ok, enabled="
                + AdvanceMaterialInspectionManager.isEnabled()
                + ", rate=" + AdvanceMaterialInspectionManager.getExposureSampleRate()
                + ", delay=" + AdvanceMaterialInspectionManager.getCaptureDelayMs()
                + "ms, maxKb=" + AdvanceMaterialInspectionManager.getImageMaxSizeKb());
    }

    public static Context appContext() {
        return sAppContext;
    }

    public static AdvanceMaterialInspectionQueue queue(Context context) {
        if (sQueue == null) {
            synchronized (AdvanceMaterialInspectionGlobal.class) {
                if (sQueue == null) {
                    sQueue = new AdvanceMaterialInspectionQueue(
                            context != null ? context : sAppContext);
                }
            }
        }
        return sQueue;
    }

    public static AdvanceMaterialInspectionDeduplicator dedup() {
        return sDedup;
    }

    public static boolean useHttps() {
        try {
            return AdvanceSetting.getInstance().useHttps;
        } catch (Throwable ignored) {
            BYCatch.onCaught(ignored, false, BYCatch.LEVEL_WARN);
            return true; // 异常时回退 https（安全默认），不放行采集
        }
    }
}
