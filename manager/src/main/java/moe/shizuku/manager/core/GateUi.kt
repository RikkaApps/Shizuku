package moe.shizuku.manager.core

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.design.BannerSeverity
import moe.shizuku.manager.design.BannerView

/**
 * Renders a [GateState] into a [BannerView] with an actionable button.
 * Used by every new screen so that "Shizuku is not running" / "permission not
 * granted" is always visible instead of a silent failure.
 */
object GateUi {

    fun show(
        context: Context,
        banner: BannerView,
        state: GateState,
        onAction: (GateAction) -> Unit
    ) {
        when (state) {
            GateState.Ready -> banner.hide()
            GateState.NotInstalled -> banner.show(
                BannerSeverity.ERROR,
                null,
                context.getString(R.string.gate_state_not_installed),
                context.getString(R.string.gate_start_service),
                { onAction(GateAction.START_SERVICE) }
            )
            GateState.NotRunning -> banner.show(
                BannerSeverity.WARNING,
                context.getString(R.string.gate_state_not_running),
                context.getString(R.string.gate_explanation),
                context.getString(R.string.gate_start_service),
                { onAction(GateAction.START_SERVICE) }
            )
            GateState.NoPermission -> banner.show(
                BannerSeverity.INFO,
                context.getString(R.string.gate_state_no_permission),
                context.getString(R.string.gate_explanation),
                context.getString(R.string.gate_request_permission),
                { onAction(GateAction.GRANT_PERMISSION) }
            )
            is GateState.Failed -> banner.show(
                BannerSeverity.ERROR,
                null,
                context.getString(R.string.gate_state_failed, state.message),
                context.getString(R.string.ios_retry),
                { onAction(GateAction.START_SERVICE) }
            )
        }
    }
}
