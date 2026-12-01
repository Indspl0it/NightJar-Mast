package dev.nightjar.mast.ui.timeline.day.vm

import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import nightjar.contract.v1.NetType

/** The network ramp type of a radio, or null for a type without a ramp colour (no service, unknown). */
fun NetType.toChart(): ChartNetworkType? = when (this) {
    NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NTN_NR -> ChartNetworkType.FiveG
    NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> ChartNetworkType.FourG
    NetType.NET_TYPE_UMTS -> ChartNetworkType.ThreeG
    NetType.NET_TYPE_GSM -> ChartNetworkType.TwoG
    else -> null
}
