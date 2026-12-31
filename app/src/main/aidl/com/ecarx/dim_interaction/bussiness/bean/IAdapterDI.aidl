// DiServer.onBind 返回的整包接口。事务码必须与服务端一致：
// 1 = getIMediaDI，2 = getIPhoneDI（本应用不用，仅占位保证下一项事务码为 3），3 = getINavigationDI。
// 注意 onBind 只在首个客户端绑定时调用一次，之后所有绑定方拿到的是缓存的同一 binder，
// 因此绑定需使用 app_type="com.ecarx.di_server"，并兼容 binder 直接是 IMediaDI / INavigationDI 的情况。
package com.ecarx.dim_interaction.bussiness.bean;

import android.os.IBinder;
import com.ecarx.dim_interaction.bussiness.bean.IMediaDI;
import com.ecarx.dim_interaction.bussiness.bean.INavigationDI;

interface IAdapterDI {
    IMediaDI getIMediaDI();
    IBinder getIPhoneDI();
    INavigationDI getINavigationDI();
}
