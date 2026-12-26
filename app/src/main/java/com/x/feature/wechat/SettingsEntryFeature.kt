package com.x.feature.wechat

import com.x.core.XLog
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureSpec
import com.x.host.SettingsEntryInjector

/** 微信「我-设置」右上角入口。 */
class SettingsEntryFeature : Feature {

    override val spec: FeatureSpec = WeChatFeatures.SETTINGS_ENTRY

    override fun install(context: FeatureContext) {
        SettingsEntryInjector.install(context.hooks, context.loader, context.moduleApk, featureId = spec.id)
        XLog.i(TAG, "设置页入口已安装")
    }

    private companion object {
        const val TAG = "X/Feature"
    }
}
