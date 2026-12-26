package com.x.feature.qq

import com.x.core.XLog
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureSpec
import com.x.host.SettingsEntryInjector

/** QQ 设置页右上角入口。 */
class QqSettingsEntryFeature : Feature {

    override val spec: FeatureSpec = QqFeatures.SETTINGS_ENTRY

    override fun install(context: FeatureContext) {
        SettingsEntryInjector.install(
                context.hooks,
                context.loader,
                context.moduleApk,
                SettingsEntryInjector.QQ_SETTINGS_UI,
                "SettingActivity",
                null,
                SettingsEntryInjector.QQ_SETTINGS_FRAGMENTS,
                spec.id
        )
        XLog.i(TAG, "QQ 设置页入口已安装")
    }

    private companion object {
        const val TAG = "X/Feature"
    }
}
