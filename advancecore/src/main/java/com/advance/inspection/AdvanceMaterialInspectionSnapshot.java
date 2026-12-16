package com.advance.inspection;

import android.view.View;

import androidx.annotation.Keep;

/**
 * 曝光来源快照（不可变）。
 * <p>
 * 真实曝光发生时冻结一次，之后整个巡检会话只依赖本快照，不再读可能被后续请求覆盖的字段
 * （如 sdkSupplier.advanceReqID / reqId）。这样缓存广告的"原始加载来源"与"当前展示上下文"
 * 都能正确还原，避免串图与错误归因。
 * <p>
 * 注意：视图不放在快照里长期持有——会话通过弱引用拿视图，结束后释放。
 */
@Keep
public final class AdvanceMaterialInspectionSnapshot {

    /**
     * 广告类型（诊断用；sdk_audit 接口当前不需要 ad_type 字段）
     */
    public enum AdType {
        SPLASH, BANNER, INTERSTITIAL, REWARD_VIDEO, FULL_SCREEN_VIDEO,
        RENDER_FEED, NATIVE_EXPRESS, UNKNOWN
    }

    public final String appId;
    public final String sdkVersion;
    public final String placementId;
    public final String requestId;
    public final String adnChannelId;
    public final String adnSourceId;
    public final String adnAdspotId;
    public final String cachedReqId;
    public final boolean fromCache;
    public final AdType adType;
    /**
     * 曝光时刻 ms（冻结），sdk_audit.exposure_timestamp 用此值，不能用上报时刻
     */
    public final long exposureTimestamp;

    /**
     * 自渲染素材链接（有值则跳过截图）；JSON 字符串数组形式
     */
    public final String sourceImageUrls;
    /**
     * 开屏/信息流/banner 的取图视图；会话短生命周期内直接持有
     */
    public final View captureView;
    /**
     * 是否自渲染广告（用于自渲染视频强制走截屏判定）
     */
    public final boolean isSelfRender;
    /**
     * 自渲染数据层声明的 isVideo()（弱提示）。真正是否视频以取帧时视图树里有无播放器组件
     * （SurfaceView/TextureView）为准；本字段仅用于自渲染视频不走 source-url 短路。
     */
    public final boolean selfRenderVideo;

    private AdvanceMaterialInspectionSnapshot(Builder builder) {
        this.appId = builder.appId;
        this.sdkVersion = builder.sdkVersion;
        this.placementId = builder.placementId;
        this.requestId = builder.requestId;
        this.adnChannelId = builder.adnChannelId;
        this.adnSourceId = builder.adnSourceId;
        this.adnAdspotId = builder.adnAdspotId;
        this.cachedReqId = builder.cachedReqId;
        this.fromCache = builder.fromCache;
        this.adType = builder.adType;
        this.exposureTimestamp = builder.exposureTimestamp;
        this.sourceImageUrls = builder.sourceImageUrls;
        this.captureView = builder.captureView;
        this.isSelfRender = builder.isSelfRender;
        this.selfRenderVideo = builder.selfRenderVideo;
    }

    public static final class Builder {
        private String appId = "";
        private String sdkVersion = "";
        private String placementId = "";
        private String requestId = "";
        private String adnChannelId = "";
        private String adnSourceId = "";
        private String adnAdspotId = "";
        private String cachedReqId = "";
        private boolean fromCache;
        private AdType adType = AdType.UNKNOWN;
        private long exposureTimestamp;
        private String sourceImageUrls = "";
        private View captureView;
        private boolean isSelfRender;
        private boolean selfRenderVideo;

        public Builder sourceImageUrls(String v) {
            this.sourceImageUrls = nullToEmpty(v);
            return this;
        }

        public Builder captureView(View v) {
            this.captureView = v;
            return this;
        }

        public Builder isSelfRender(boolean v) {
            this.isSelfRender = v;
            return this;
        }

        public Builder selfRenderVideo(boolean v) {
            this.selfRenderVideo = v;
            return this;
        }

        public Builder appId(String v) {
            this.appId = nullToEmpty(v);
            return this;
        }

        public Builder sdkVersion(String v) {
            this.sdkVersion = nullToEmpty(v);
            return this;
        }

        public Builder placementId(String v) {
            this.placementId = nullToEmpty(v);
            return this;
        }

        public Builder requestId(String v) {
            this.requestId = nullToEmpty(v);
            return this;
        }

        public Builder adnChannelId(String v) {
            this.adnChannelId = nullToEmpty(v);
            return this;
        }

        public Builder adnSourceId(String v) {
            this.adnSourceId = nullToEmpty(v);
            return this;
        }

        public Builder adnAdspotId(String v) {
            this.adnAdspotId = nullToEmpty(v);
            return this;
        }

        public Builder cachedReqId(String v) {
            this.cachedReqId = nullToEmpty(v);
            return this;
        }

        public Builder fromCache(boolean v) {
            this.fromCache = v;
            return this;
        }

        public Builder adType(AdType v) {
            this.adType = v == null ? AdType.UNKNOWN : v;
            return this;
        }

        public Builder exposureTimestamp(long v) {
            this.exposureTimestamp = v;
            return this;
        }

        public AdvanceMaterialInspectionSnapshot build() {
            return new AdvanceMaterialInspectionSnapshot(this);
        }
    }

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    @Override
    public String toString() {
        return "AdvanceMaterialInspectionSnapshot{placement=" + placementId
                + ", adType=" + adType + ", channel=" + adnChannelId
                + ", reqId=" + requestId + ", fromCache=" + fromCache + '}';
    }
}
