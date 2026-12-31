package com.hinnka.mycasting.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.hinnka.mycasting.R
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.ProtocolState
import com.hinnka.mycasting.core.model.ProtocolStatus
import com.hinnka.mycasting.core.model.ReceiverState
import com.hinnka.mycasting.core.network.NetworkInfo
import com.hinnka.mycasting.ui.util.MiracastUiPolicy
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.GuideTab
import com.hinnka.mycasting.ui.util.MiracastUiPolicy.StandbyFocusTarget

/**
 * Controls the Android TV / Projector Standby Dashboard:
 * header (device name, network, clock), live protocol status cards,
 * D-pad switchable 3-step casting guides, and bottom action bar.
 */
class StandbyViewController(
    private val rootView: View,
    private val onRepairClicked: () -> Unit,
    private val onSettingsClicked: () -> Unit,
    private val onPermissionsClicked: () -> Unit,
    private val initialMiracastSupported: Boolean = true,
) {
    private val context: Context = rootView.context

    // Header
    private val tvDeviceName: TextView = rootView.findViewById(R.id.tv_device_name)
    private val ivNetworkIcon: ImageView = rootView.findViewById(R.id.iv_network_icon)
    private val tvNetworkInfo: TextView = rootView.findViewById(R.id.tv_network_info)

    // Protocol status cards
    private val dotAirplay: View = rootView.findViewById(R.id.dot_airplay)
    private val tvAirplayState: TextView = rootView.findViewById(R.id.tv_airplay_state)
    private val tvAirplayDetail: TextView = rootView.findViewById(R.id.tv_airplay_detail)

    private val dotDlna: View = rootView.findViewById(R.id.dot_dlna)
    private val tvDlnaState: TextView = rootView.findViewById(R.id.tv_dlna_state)
    private val tvDlnaDetail: TextView = rootView.findViewById(R.id.tv_dlna_detail)

    private val dotLanMirror: View = rootView.findViewById(R.id.dot_lan_mirror)
    private val tvLanMirrorState: TextView = rootView.findViewById(R.id.tv_lan_mirror_state)
    private val tvLanMirrorDetail: TextView = rootView.findViewById(R.id.tv_lan_mirror_detail)

    private val dotLelink: View = rootView.findViewById(R.id.dot_lelink)
    private val tvLelinkState: TextView = rootView.findViewById(R.id.tv_lelink_state)
    private val tvLelinkDetail: TextView = rootView.findViewById(R.id.tv_lelink_detail)

    private val cardMiracast: View = rootView.findViewById(R.id.card_protocol_miracast)
    private val dotMiracast: View = rootView.findViewById(R.id.dot_miracast)
    private val tvMiracastState: TextView = rootView.findViewById(R.id.tv_miracast_state)
    private val tvMiracastDetail: TextView = rootView.findViewById(R.id.tv_miracast_detail)

    // Interactive guide tabs & steps (Priority: AirPlay -> DLNA -> Lelink -> Miracast -> Backup Sender)
    private val tabAirplay: TextView = rootView.findViewById(R.id.tab_guide_airplay)
    private val tabDlna: TextView = rootView.findViewById(R.id.tab_guide_dlna)
    private val tabLelink: TextView = rootView.findViewById(R.id.tab_guide_lelink)
    private val tabMiracast: TextView = rootView.findViewById(R.id.tab_guide_miracast)
    private val tabLanMirror: TextView = rootView.findViewById(R.id.tab_guide_lan_mirror)

    private val tvStep1Title: TextView = rootView.findViewById(R.id.tv_guide_step1_title)
    private val tvStep1Desc: TextView = rootView.findViewById(R.id.tv_guide_step1_desc)
    private val tvStep2Title: TextView = rootView.findViewById(R.id.tv_guide_step2_title)
    private val tvStep2Desc: TextView = rootView.findViewById(R.id.tv_guide_step2_desc)
    private val tvStep3Title: TextView = rootView.findViewById(R.id.tv_guide_step3_title)
    private val tvStep3Desc: TextView = rootView.findViewById(R.id.tv_guide_step3_desc)

    // Bottom D-pad action bar
    private val btnRepair: LinearLayout = rootView.findViewById(R.id.btn_repair)
    private val btnSettings: LinearLayout = rootView.findViewById(R.id.btn_settings)
    private val btnPermissions: LinearLayout = rootView.findViewById(R.id.btn_permissions)

    private var currentGuideTab: GuideTab = GuideTab.AIRPLAY
    private var miracastSupported: Boolean = initialMiracastSupported
    private var lastDeviceName: String = "PrismCast TV"
    private var lastNetworkLabel: String = context.getString(R.string.network_wifi_default)

    init {
        setupFocusEffects()
        setupGuideTabs()
        setupActionButtons()
        applyMiracastAndPermissionsLayout(
            isMiracastSupported = initialMiracastSupported,
            hasMissingPermissions = false,
        )
        selectGuideTab(GuideTab.AIRPLAY)
    }

    fun show() {
        rootView.visibility = View.VISIBLE
        ensureFocus()
    }

    fun hide() {
        rootView.visibility = View.GONE
    }

    fun ensureFocus() {
        if (rootView.visibility == View.VISIBLE && rootView.findFocus() == null) {
            btnRepair.requestFocus()
        }
    }

    fun render(
        state: ReceiverState,
        networkInfo: NetworkInfo,
        hasMissingPermissions: Boolean,
        isMiracastSupported: Boolean = MiracastUiPolicy.isMiracastAvailable(
            initialCapabilitySupported = initialMiracastSupported,
            miracastStatus = state.protocolStatuses[CastProtocol.MIRACAST],
        ),
    ) {
        lastDeviceName = state.deviceName.ifBlank { context.getString(R.string.app_name) }
        tvDeviceName.text = lastDeviceName

        renderNetwork(state, networkInfo)
        applyMiracastAndPermissionsLayout(
            isMiracastSupported = isMiracastSupported,
            hasMissingPermissions = hasMissingPermissions,
        )
        renderProtocolCard(
            status = state.protocolStatuses[CastProtocol.AIRPLAY],
            defaultSubtitle = context.getString(R.string.protocol_airplay_sub),
            dotView = dotAirplay,
            stateView = tvAirplayState,
            detailView = tvAirplayDetail,
        )
        renderProtocolCard(
            status = state.protocolStatuses[CastProtocol.DLNA],
            defaultSubtitle = context.getString(R.string.protocol_dlna_sub),
            dotView = dotDlna,
            stateView = tvDlnaState,
            detailView = tvDlnaDetail,
        )
        renderProtocolCard(
            status = state.protocolStatuses[CastProtocol.LAN_MIRROR],
            defaultSubtitle = context.getString(R.string.protocol_lan_mirror_sub),
            dotView = dotLanMirror,
            stateView = tvLanMirrorState,
            detailView = tvLanMirrorDetail,
        )
        renderProtocolCard(
            status = state.protocolStatuses[CastProtocol.LELINK],
            defaultSubtitle = context.getString(R.string.protocol_lelink_sub),
            dotView = dotLelink,
            stateView = tvLelinkState,
            detailView = tvLelinkDetail,
        )
        if (isMiracastSupported) {
            renderProtocolCard(
                status = state.protocolStatuses[CastProtocol.MIRACAST],
                defaultSubtitle = context.getString(R.string.protocol_miracast_sub),
                dotView = dotMiracast,
                stateView = tvMiracastState,
                detailView = tvMiracastDetail,
            )
        }

        renderGuideContent()
    }

    private fun renderNetwork(state: ReceiverState, networkInfo: NetworkInfo) {
        val isEthernet = networkInfo.isEthernet
        ivNetworkIcon.setImageResource(if (isEthernet) R.drawable.ic_ethernet else R.drawable.ic_wifi)

        val resolvedName = when {
            isEthernet -> context.getString(R.string.network_ethernet)
            !state.networkName.isNullOrBlank() -> state.networkName
            !networkInfo.networkName.isNullOrBlank() -> networkInfo.networkName
            else -> context.getString(R.string.network_wifi_default)
        }
        val ip = state.ipAddress ?: networkInfo.ipAddress
        lastNetworkLabel = resolvedName

        if (state.isNetworkConnected || !ip.isNullOrBlank()) {
            val ipText = ip ?: context.getString(R.string.network_no_ip)
            tvNetworkInfo.text = context.getString(R.string.network_connected_format, resolvedName, ipText)
            tvNetworkInfo.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        } else {
            tvNetworkInfo.text = context.getString(R.string.network_disconnected)
            tvNetworkInfo.setTextColor(ContextCompat.getColor(context, R.color.status_starting))
        }
    }

    private fun renderProtocolCard(
        status: ProtocolStatus?,
        defaultSubtitle: String,
        dotView: View,
        stateView: TextView,
        detailView: TextView,
    ) {
        val protocolState = status?.state ?: ProtocolState.DISABLED
        val colorRes: Int
        val stateLabel: String
        val detailText: String

        when (protocolState) {
            ProtocolState.READY -> {
                colorRes = R.color.status_ready
                stateLabel = context.getString(R.string.status_ready)
                detailText = formatReadyDetail(status, defaultSubtitle)
            }
            ProtocolState.CONNECTED -> {
                colorRes = R.color.status_active
                stateLabel = context.getString(R.string.status_active)
                detailText = formatReadyDetail(status, defaultSubtitle)
            }
            ProtocolState.STARTING -> {
                colorRes = R.color.status_starting
                stateLabel = context.getString(R.string.status_starting)
                detailText = status?.detail?.takeIf { it.isNotBlank() } ?: defaultSubtitle
            }
            ProtocolState.ERROR -> {
                colorRes = R.color.status_error
                stateLabel = context.getString(R.string.status_error)
                detailText = status?.errorMessage?.takeIf { it.isNotBlank() }
                    ?: status?.detail?.takeIf { it.isNotBlank() }
                    ?: defaultSubtitle
            }
            ProtocolState.DISABLED -> {
                colorRes = R.color.status_disabled
                stateLabel = context.getString(R.string.status_disabled)
                detailText = context.getString(R.string.status_disabled_hint)
            }
            ProtocolState.UNSUPPORTED -> {
                colorRes = R.color.status_disabled
                stateLabel = context.getString(R.string.status_unsupported)
                detailText = status?.detail?.takeIf { it.isNotBlank() } ?: defaultSubtitle
            }
        }

        val resolvedColor = ContextCompat.getColor(context, colorRes)
        ViewCompat.setBackgroundTintList(dotView, ColorStateList.valueOf(resolvedColor))
        stateView.text = stateLabel
        stateView.setTextColor(resolvedColor)
        detailView.text = detailText
        detailView.setTextColor(
            ContextCompat.getColor(
                context,
                if (protocolState == ProtocolState.ERROR) R.color.status_error else R.color.text_muted,
            ),
        )
    }

    private fun formatReadyDetail(status: ProtocolStatus?, fallback: String): String {
        val port = status?.port
        val detail = status?.detail?.takeIf { it.isNotBlank() }
        return when {
            port != null && port > 0 -> {
                val portStr = context.getString(R.string.status_port_format, port)
                if (detail != null && !detail.contains(port.toString())) {
                    "$portStr · $detail"
                } else {
                    "$portStr · $fallback"
                }
            }
            detail != null -> detail
            else -> fallback
        }
    }

    private fun applyMiracastAndPermissionsLayout(
        isMiracastSupported: Boolean,
        hasMissingPermissions: Boolean,
    ) {
        miracastSupported = isMiracastSupported
        val spec = MiracastUiPolicy.computeStandbyLayoutSpec(
            isMiracastSupported = isMiracastSupported,
            hasMissingPermissions = hasMissingPermissions,
            currentTab = currentGuideTab,
        )

        val miracastTabWasFocused = tabMiracast.hasFocus()
        val permissionsBtnWasFocused = btnPermissions.hasFocus()

        cardMiracast.visibility = if (spec.showMiracastCard) View.VISIBLE else View.GONE
        tabMiracast.visibility = if (spec.showMiracastGuideTab) View.VISIBLE else View.GONE
        btnPermissions.visibility = if (hasMissingPermissions) View.VISIBLE else View.GONE

        tabAirplay.nextFocusRightId = resolveFocusTargetId(spec.airplayTabNextFocusRight)
        tabDlna.nextFocusLeftId = resolveFocusTargetId(spec.dlnaTabNextFocusLeft)
        tabDlna.nextFocusRightId = resolveFocusTargetId(spec.dlnaTabNextFocusRight)
        tabDlna.nextFocusDownId = resolveFocusTargetId(spec.dlnaTabNextFocusDown)
        tabLelink.nextFocusLeftId = resolveFocusTargetId(spec.lelinkTabNextFocusLeft)
        tabLelink.nextFocusRightId = resolveFocusTargetId(spec.lelinkTabNextFocusRight)
        tabLelink.nextFocusDownId = resolveFocusTargetId(spec.lelinkTabNextFocusDown)
        tabMiracast.nextFocusLeftId = resolveFocusTargetId(spec.miracastTabNextFocusLeft)
        tabMiracast.nextFocusRightId = resolveFocusTargetId(spec.miracastTabNextFocusRight)
        tabMiracast.nextFocusDownId = resolveFocusTargetId(spec.miracastTabNextFocusDown)
        tabLanMirror.nextFocusLeftId = resolveFocusTargetId(spec.lanMirrorTabNextFocusLeft)
        tabLanMirror.nextFocusRightId = resolveFocusTargetId(spec.lanMirrorTabNextFocusRight)
        tabLanMirror.nextFocusDownId = resolveFocusTargetId(spec.lanMirrorTabNextFocusDown)
        btnSettings.nextFocusUpId = resolveFocusTargetId(spec.settingsBtnNextFocusUp)
        btnSettings.nextFocusRightId = resolveFocusTargetId(spec.settingsBtnNextFocusRight)
        btnPermissions.nextFocusUpId = resolveFocusTargetId(spec.permissionsBtnNextFocusUp)

        if (spec.activeGuideTab != currentGuideTab) {
            selectGuideTab(spec.activeGuideTab)
        }
        if (!spec.showMiracastGuideTab && miracastTabWasFocused) {
            tabLelink.requestFocus()
        }
        if (!hasMissingPermissions && permissionsBtnWasFocused) {
            btnSettings.requestFocus()
        }
    }

    private fun resolveFocusTargetId(target: StandbyFocusTarget): Int = when (target) {
        StandbyFocusTarget.TAB_AIRPLAY -> R.id.tab_guide_airplay
        StandbyFocusTarget.TAB_DLNA -> R.id.tab_guide_dlna
        StandbyFocusTarget.TAB_LELINK -> R.id.tab_guide_lelink
        StandbyFocusTarget.TAB_MIRACAST -> R.id.tab_guide_miracast
        StandbyFocusTarget.TAB_LAN_MIRROR -> R.id.tab_guide_lan_mirror
        StandbyFocusTarget.BTN_REPAIR -> R.id.btn_repair
        StandbyFocusTarget.BTN_SETTINGS -> R.id.btn_settings
        StandbyFocusTarget.BTN_PERMISSIONS -> R.id.btn_permissions
    }

    private fun setupGuideTabs() {
        val bindTab: (TextView, GuideTab) -> Unit = { tabView, tab ->
            tabView.setOnClickListener { selectGuideTab(tab) }
            tabView.setOnFocusChangeListener { v, hasFocus ->
                applyFocusScale(v, hasFocus)
                if (hasFocus) {
                    selectGuideTab(tab)
                }
            }
        }
        bindTab(tabAirplay, GuideTab.AIRPLAY)
        bindTab(tabDlna, GuideTab.DLNA)
        bindTab(tabLelink, GuideTab.LELINK)
        bindTab(tabMiracast, GuideTab.MIRACAST)
        bindTab(tabLanMirror, GuideTab.LAN_MIRROR)
    }

    private fun selectGuideTab(tab: GuideTab) {
        val resolvedTab = MiracastUiPolicy.resolveGuideTab(tab, miracastSupported)
        currentGuideTab = resolvedTab
        updateTabStyle(tabAirplay, resolvedTab == GuideTab.AIRPLAY)
        updateTabStyle(tabDlna, resolvedTab == GuideTab.DLNA)
        updateTabStyle(tabLelink, resolvedTab == GuideTab.LELINK)
        updateTabStyle(tabMiracast, resolvedTab == GuideTab.MIRACAST)
        updateTabStyle(tabLanMirror, resolvedTab == GuideTab.LAN_MIRROR, isSecondary = true)
        renderGuideContent()
    }

    private fun updateTabStyle(tabView: TextView, selected: Boolean, isSecondary: Boolean = false) {
        tabView.isSelected = selected
        val colorRes = when {
            selected -> R.color.accent_cyan
            isSecondary -> R.color.text_muted
            else -> R.color.text_secondary
        }
        tabView.setTextColor(ContextCompat.getColor(context, colorRes))
    }

    private fun renderGuideContent() {
        when (currentGuideTab) {
            GuideTab.AIRPLAY -> {
                tvStep1Title.setText(R.string.guide_airplay_s1_title)
                tvStep1Desc.text = context.getString(R.string.guide_airplay_s1_desc, lastNetworkLabel)
                tvStep2Title.setText(R.string.guide_airplay_s2_title)
                tvStep2Desc.setText(R.string.guide_airplay_s2_desc)
                tvStep3Title.setText(R.string.guide_airplay_s3_title)
                tvStep3Desc.text = context.getString(R.string.guide_airplay_s3_desc, lastDeviceName)
            }
            GuideTab.DLNA -> {
                tvStep1Title.setText(R.string.guide_dlna_s1_title)
                tvStep1Desc.text = context.getString(R.string.guide_dlna_s1_desc, lastNetworkLabel)
                tvStep2Title.setText(R.string.guide_dlna_s2_title)
                tvStep2Desc.setText(R.string.guide_dlna_s2_desc)
                tvStep3Title.setText(R.string.guide_dlna_s3_title)
                tvStep3Desc.text = context.getString(R.string.guide_dlna_s3_desc, lastDeviceName)
            }
            GuideTab.LELINK -> {
                tvStep1Title.setText(R.string.guide_lelink_s1_title)
                tvStep1Desc.text = context.getString(R.string.guide_lelink_s1_desc, lastNetworkLabel)
                tvStep2Title.setText(R.string.guide_lelink_s2_title)
                tvStep2Desc.setText(R.string.guide_lelink_s2_desc)
                tvStep3Title.setText(R.string.guide_lelink_s3_title)
                tvStep3Desc.text = context.getString(R.string.guide_lelink_s3_desc, lastDeviceName)
            }
            GuideTab.MIRACAST -> {
                tvStep1Title.setText(R.string.guide_miracast_s1_title)
                tvStep1Desc.setText(R.string.guide_miracast_s1_desc)
                tvStep2Title.setText(R.string.guide_miracast_s2_title)
                tvStep2Desc.setText(R.string.guide_miracast_s2_desc)
                tvStep3Title.setText(R.string.guide_miracast_s3_title)
                tvStep3Desc.text = context.getString(R.string.guide_miracast_s3_desc, lastDeviceName)
            }
            GuideTab.LAN_MIRROR -> {
                tvStep1Title.setText(R.string.guide_lan_mirror_s1_title)
                tvStep1Desc.setText(R.string.guide_lan_mirror_s1_desc)
                tvStep2Title.setText(R.string.guide_lan_mirror_s2_title)
                tvStep2Desc.text = context.getString(R.string.guide_lan_mirror_s2_desc, lastDeviceName)
                tvStep3Title.setText(R.string.guide_lan_mirror_s3_title)
                tvStep3Desc.setText(R.string.guide_lan_mirror_s3_desc)
            }
        }
    }

    private fun setupActionButtons() {
        btnRepair.setOnClickListener { onRepairClicked() }
        btnSettings.setOnClickListener { onSettingsClicked() }
        btnPermissions.setOnClickListener { onPermissionsClicked() }
    }

    private fun setupFocusEffects() {
        val buttons = listOf(btnRepair, btnSettings, btnPermissions)
        buttons.forEach { button ->
            button.setOnFocusChangeListener { v, hasFocus ->
                applyFocusScale(v, hasFocus)
            }
        }
    }

    private fun applyFocusScale(view: View, hasFocus: Boolean) {
        val targetScale = if (hasFocus) 1.03f else 1.0f
        view.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(100L)
            .start()
    }
}
