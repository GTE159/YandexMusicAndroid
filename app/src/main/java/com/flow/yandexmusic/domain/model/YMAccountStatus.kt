package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.OffsetDateTime

@Immutable
@Serializable
data class YMAccountInfo(
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val uid: String? = null,
    val login: String? = null,
    val fullName: String? = null,
    val displayName: String? = null,
    val firstName: String? = null,
    val secondName: String? = null,
    val registered: Boolean? = null,
    val now: String? = null
)

@Immutable
@Serializable
data class YMPermissionsInfo(
    val until: String? = null,
    val values: List<String>? = null,
    @SerialName("default")
    val defaults: List<String>? = null
)

@Immutable
@Serializable
data class YMPlusInfo(
    val hasPlus: Boolean? = null,
    val isTutorialCompleted: Boolean? = null
)

@Immutable
@Serializable
data class YMAutoRenewableInfo(
    val expires: String? = null,
    val finished: Boolean? = null
)

@Immutable
@Serializable
data class YMNonAutoRenewableInfo(
    val start: String? = null,
    val end: String? = null
)

@Immutable
@Serializable
data class YMSubscriptionInfo(
    val hadAnySubscription: Boolean? = null,
    val canStartTrial: Boolean? = null,
    val autoRenewable: List<YMAutoRenewableInfo>? = null,
    val familyAutoRenewable: List<YMAutoRenewableInfo>? = null,
    val nonAutoRenewable: YMNonAutoRenewableInfo? = null
)

@Immutable
@Serializable
data class YMAccountStatus(
    val account: YMAccountInfo? = null,
    val permissions: YMPermissionsInfo? = null,
    val plus: YMPlusInfo? = null,
    val subscription: YMSubscriptionInfo? = null
) {
    val userId: String?
        get() = account?.uid

    val displayName: String
        get() = account?.displayName
            ?: account?.fullName
            ?: account?.login
            ?: "User"

    val hadAnySubscription: Boolean
        get() = subscription?.hadAnySubscription ?: false

    val hasActiveSubscription: Boolean
        get() {
            val referenceDate = account?.now?.let(::parseIsoInstant) ?: Instant.now()

            // 1. Authoritative Yandex Plus flag from API
            if (plus?.hasPlus == true) {
                return true
            }

            // 2. Active autoRenewable or familyAutoRenewable subscription
            val autoActive = subscription?.autoRenewable?.any { sub ->
                sub.finished != true && (
                    sub.expires == null ||
                        (parseIsoInstant(sub.expires) ?: Instant.MIN).isAfter(referenceDate)
                    )
            } == true
            if (autoActive) return true

            val familyActive = subscription?.familyAutoRenewable?.any { sub ->
                sub.finished != true && (
                    sub.expires == null ||
                        (parseIsoInstant(sub.expires) ?: Instant.MIN).isAfter(referenceDate)
                    )
            } == true
            if (familyActive) return true

            // Active nonAutoRenewable subscription
            val nonAutoEnd = subscription?.nonAutoRenewable?.end?.let(::parseIsoInstant)
            if (nonAutoEnd != null && nonAutoEnd.isAfter(referenceDate)) {
                return true
            }

            // 3. Explicit permissions check
            val untilDate = permissions?.until?.let(::parseIsoInstant)
            if (untilDate != null && untilDate.isBefore(referenceDate)) {
                return false
            }

            val values = permissions?.values
            if (values != null && (values.contains("play-full-tracks") || values.contains("play-premium-tracks"))) {
                return true
            }

            return false
        }

    companion object {
        fun parseIsoInstant(raw: String): Instant? {
            return try {
                Instant.parse(raw)
            } catch (_: Exception) {
                try {
                    OffsetDateTime.parse(raw).toInstant()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}
