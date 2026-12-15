package org.waxmoon.play.proxy

import android.os.Bundle
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.EngineProviderRole
import com.ark.vdroid.waxmoon.engine.VirtualEngine

open class ProxyProvider(
    private val engine: VirtualEngine = DexWaxmoonEngine
) : ProxyFileProvider(rewriteUri = engine::rewriteProxyUri) {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return engine.callProvider(EngineProviderRole.PROXY, method, arg, extras)
    }

    class P0 : ProxyProvider()
    class P1 : ProxyProvider()
    class P2 : ProxyProvider()
    class P3 : ProxyProvider()
    class P4 : ProxyProvider()
    class P5 : ProxyProvider()
    class P6 : ProxyProvider()
    class P7 : ProxyProvider()
    class P8 : ProxyProvider()
    class P9 : ProxyProvider()
    class P10 : ProxyProvider()
    class P11 : ProxyProvider()
    class P12 : ProxyProvider()
    class P13 : ProxyProvider()
    class P14 : ProxyProvider()
    class P15 : ProxyProvider()
    class P16 : ProxyProvider()
    class P17 : ProxyProvider()
    class P18 : ProxyProvider()
    class P19 : ProxyProvider()
    class P20 : ProxyProvider()
    class P21 : ProxyProvider()
    class P22 : ProxyProvider()
    class P23 : ProxyProvider()
    class P24 : ProxyProvider()
    class P25 : ProxyProvider()
    class P26 : ProxyProvider()
    class P27 : ProxyProvider()
    class P28 : ProxyProvider()
    class P29 : ProxyProvider()
    class P30 : ProxyProvider()
    class P31 : ProxyProvider()
    class P32 : ProxyProvider()
    class P33 : ProxyProvider()
    class P34 : ProxyProvider()
    class P35 : ProxyProvider()
    class P36 : ProxyProvider()
    class P37 : ProxyProvider()
    class P38 : ProxyProvider()
    class P39 : ProxyProvider()
    class P40 : ProxyProvider()
    class P41 : ProxyProvider()
    class P42 : ProxyProvider()
    class P43 : ProxyProvider()
    class P44 : ProxyProvider()
    class P45 : ProxyProvider()
    class P46 : ProxyProvider()
    class P47 : ProxyProvider()
    class P48 : ProxyProvider()
    class P49 : ProxyProvider()
}
