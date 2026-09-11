package com.cosine.workbench.push;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import cn.jpush.android.api.JPushInterface;

/**
 * 极光推送原生桥（M10b，仅 Android 壳内可用；Web 端由 JS 侧 isNative() 门控不触达）。
 *
 * <p>注册方式：本地插件，MainActivity#onCreate 中 super 之前 registerPlugin(JPushPlugin.class)。
 * load() 在 Bridge 创建插件实例时回调——在此做 SDK init（AppKey 来自
 * manifestPlaceholders JPUSH_APPKEY，构建期由 app/build.gradle 从仓库根 .env 解析注入）。
 *
 * <p>JS 侧经 Capacitor.registerPlugin('JPush') 代理调用 getRegistrationId；
 * 返回空串 = registration id 尚未就绪（JPush 异步注册中），由调用方稍后重试。
 * rid 属设备敏感标识，仅随设备注册报文上行 /api/devices/register，不打日志。
 */
@CapacitorPlugin(name = "JPush")
public class JPushPlugin extends Plugin {

    @Override
    public void load() {
        // 正式构建关调试日志；InitProvider 已随进程装配，此处显式 init 确保通道启动
        JPushInterface.setDebugMode(false);
        JPushInterface.init(getContext());
    }

    /** @return { value: string } —— 空串=未就绪 */
    @PluginMethod
    public void getRegistrationId(PluginCall call) {
        String rid = JPushInterface.getRegistrationID(getContext());
        JSObject ret = new JSObject();
        ret.put("value", rid == null ? "" : rid);
        call.resolve(ret);
    }
}
