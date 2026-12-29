package com.msrewards.mobile

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
data object DashboardKey : NavKey

@Serializable
data class LoginKey(val accountId: String? = null) : NavKey

@Serializable
data object AboutKey : NavKey

@Serializable
data object ExtrasKey : NavKey
