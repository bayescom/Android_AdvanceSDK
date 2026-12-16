package com.advance.upload;

import androidx.annotation.Keep;

/**
 * 图片上传回调。
 * <p>
 * 约定：
 * <ul>
 *   <li>HTTP 200 且响应体可解析 → {@link #onSuccess}，包含 SUCCESS / PARTIAL_SUCCESS / ALL_FAILED，
 *       由业务侧读 {@link AdvanceImageUploadResult#msg} 判定</li>
 *   <li>参数非法、本地 IO 失败、传输失败、响应解析失败、队列已满 → {@link #onFailed}</li>
 * </ul>
 * 线程：默认在 SDK 工作线程回调；配置 callbackOnMainThread 后可切主线程。
 */
@Keep
public interface AdvanceImageUploadCallBack {

    void onSuccess(AdvanceImageUploadResult result);

    void onFailed(int code, String reason);
}
