plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
    api(project(":core:common"))
    // 元数据通道 AES-GCM 用轻量级 API（纯 Java，不走系统 JCA Provider，兼容安卓 4.4）。
    implementation(libs.bouncycastle.prov)
}
