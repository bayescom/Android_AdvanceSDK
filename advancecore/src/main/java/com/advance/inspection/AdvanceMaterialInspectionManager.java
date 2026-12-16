package com.advance.inspection;

import androidx.annotation.Keep;

import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;

import org.json.JSONObject;

/**
 * advance 侧「素材巡检配置」入口（薄持有层）。
 * <p>
 * 与 {@code AdvanceFreqCapManager} / {@code TrackRetryManager} 同一套路：
 * 配置由服务端下发（sdk_config 的 material_inspection_config 节点），业务侧只跟本类打交道。
 * <p>
 * 持有不可变配置对象， {@code volatile} 发布：updateConfig 只在配置刷新时调用（非热路径），
 * 曝光热路径读 getter 无锁。未下发配置时保持默认值（enable=0，巡检关闭），
 * 既有广告链路行为完全不变。
 */
@Keep
public final class AdvanceMaterialInspectionManager {

    private static volatile AdvanceMaterialInspectionConfig sConfig =
            AdvanceMaterialInspectionConfig.defaults();

    private AdvanceMaterialInspectionManager() {
        // 工具类，禁止实例化
    }

    /**
     * 一次性下发素材巡检配置（sdk_config 中的 material_inspection_config 节点）。
     * 节点为 null / 空 / 解析失败时沿用当前值，不做清空。
     */
    public static void updateConfig(JSONObject materialInspectionConfig) {
        try {
            AdvanceMaterialInspectionConfig parsed =
                    AdvanceMaterialInspectionConfig.fromJson(materialInspectionConfig);
            if (parsed != null) {
                sConfig = parsed;
                LogUtil.devDebug("[AdvMaterialConfig] updated: enable=" + parsed.enable
                        + ", rate=" + parsed.exposureSampleRate
                        + ", delay=" + parsed.captureDelayMs + "ms"
                        + ", maxKb=" + parsed.imageMaxSizeKb);
            } else {
                LogUtil.devDebug("[AdvMaterialConfig] node missing/empty, keep current: " + sConfig);
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /**
     * 当前配置快照（不可变对象）。
     */
    public static AdvanceMaterialInspectionConfig getConfig() {
        return sConfig;
    }

    /**
     * 是否启用素材巡检，enable==1。
     */
    public static boolean isEnabled() {
        return sConfig.isEnabled();
    }

    /**
     * 曝光采样比例，[0,1]，默认 0.01。
     */
    public static float getExposureSampleRate() {
        return sConfig.exposureSampleRate;
    }

    /**
     * 曝光后延迟采样时间 ms，默认 1000。
     */
    public static int getCaptureDelayMs() {
        return sConfig.captureDelayMs;
    }

    /**
     * 上传图片大小上限 KB，默认 500。
     */
    public static int getImageMaxSizeKb() {
        return sConfig.imageMaxSizeKb;
    }

    /**
     * 上传图片大小上限字节数（KB × 1024）。
     */
    public static long getImageMaxSizeBytes() {
        return sConfig.getImageMaxSizeBytes();
    }

    /**
     * 调试用。
     */
    public static String dump() {
        return sConfig.toString();
    }
}
