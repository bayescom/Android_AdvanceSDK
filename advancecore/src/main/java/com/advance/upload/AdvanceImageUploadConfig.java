package com.advance.upload;

import androidx.annotation.Keep;

import com.bayes.sdk.basic.model.BYBaseModel;

/**
 * 图片上传配置。
 * <p>
 * 默认值对齐服务端接口文档：POST multipart/form-data，字段名 images，
 * ≤9 张，单张 ≤5MB，总 ≤20MB。
 * <p>
 * 说明：本包为聚合 SDK 自有能力（素材巡检上传用），不依赖基础库的 upload 能力。
 */
@Keep
public class AdvanceImageUploadConfig extends BYBaseModel {

    public static final String DEFAULT_UPLOAD_URL = "https://cruiser.bayescom.cn/upload_images";
    public static final int MAX_IMAGE_COUNT = 9;
    public static final long MAX_SINGLE_BYTES = 5L * 1024 * 1024;
    public static final long MAX_TOTAL_BYTES = 20L * 1024 * 1024;
    public static final String DEFAULT_FIELD_NAME = "images";

    /**
     * 参数非法：空列表 / 超数量 / 超体积 / 格式不支持 / 来源不可读
     */
    public static final int ERR_INVALID_PARAM = 1010;
    /**
     * 本地 IO 失败：读文件 / 打开 Uri 失败
     */
    public static final int ERR_LOCAL_IO = 1011;
    /**
     * 响应解析失败：非 JSON / 缺字段
     */
    public static final int ERR_PARSE_FAILED = 1012;
    /**
     * 任务被拒绝：上传队列已满
     */
    public static final int ERR_TASK_REJECTED = 1013;
    /**
     * 请求超时（语义对齐基础库 BYError.ERR_NET_TIME_OUT_INT = 1000）
     */
    public static final int ERR_NET_TIME_OUT = 1020;
    /**
     * 网络失败 / HTTP 非 200（语义对齐 BYError.ERR_NET_FAILED_INT = 1001）
     */
    public static final int ERR_NET_FAILED = 1021;
    /**
     * 代码执行异常（语义对齐 BYError.ERR_CODE_EXCEPTION_INT = 1002）
     */
    public static final int ERR_CODE_EXCEPTION = 1022;

    /**
     * 上传地址，置空时使用 {@link #DEFAULT_UPLOAD_URL}
     */
    public String uploadUrl = DEFAULT_UPLOAD_URL;
    /**
     * 连接超时，默认 10s
     */
    public int connectTimeoutMs = 10_000;
    /**
     * 读超时，默认 60s（20MB 上传显著慢于普通接口）
     */
    public int readTimeoutMs = 60_000;
    /**
     * 是否切主线程回调，默认 false
     */
    public boolean callbackOnMainThread = false;
    /**
     * multipart 字段名，接口固定 images
     */
    public String fieldName = DEFAULT_FIELD_NAME;
}
