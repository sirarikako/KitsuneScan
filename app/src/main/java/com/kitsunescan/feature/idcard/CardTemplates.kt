package com.kitsunescan.feature.idcard

import androidx.annotation.StringRes
import com.kitsunescan.R
import java.util.Locale

// Unlike the ordinary print editor's MmSize, S38 accepts positive sub-millimetre input.
internal data class CardSize(val width: Double, val height: Double) {
    init { require(width.isFinite() && width > 0 && height.isFinite() && height > 0) }
    val aspect get() = width / height
}

internal val identityCard = CardSize(85.60, 53.98)
private val motorDocument = CardSize(88.00, 60.00)
internal const val CARD_GAP_MM = 30.0

/** Stable identity is separate from a shared physical specification. */
internal enum class CardType(@StringRes val label: Int, val size: CardSize = identityCard,
    @StringRes val first: Int = R.string.card_front, @StringRes val second: Int? = R.string.card_back,
    val cornerFraction: Float = 0f) {
    ID(R.string.card_type_id, cornerFraction = .035f),
    BANK(R.string.card_type_bank, cornerFraction = .035f),
    SOCIAL(R.string.card_type_social, cornerFraction = .035f),
    PASSPORT(R.string.card_type_passport, CardSize(125.0, 88.0), R.string.card_personal_page, null),
    DRIVER(R.string.card_type_driver, motorDocument, R.string.card_main_page, R.string.card_aux_page, .045f),
    VEHICLE(R.string.card_type_vehicle, motorDocument, R.string.card_main_page, R.string.card_aux_page, .045f),
    HOUSEHOLD(R.string.card_type_household, CardSize(140.0, 105.0), R.string.card_household_first, R.string.card_household_self),
    CUSTOM(R.string.card_type_custom);

    fun resolve(custom: CustomCard = CustomCard()): CardSpec = if (this == CUSTOM)
        CardSpec(this, custom.lastValid, if (custom.doubleSided) second else null)
    else CardSpec(this, size, second)
}

internal data class CardSpec(val type: CardType, val size: CardSize, @StringRes val second: Int?) {
    val doubleSided get() = second != null
    fun active(faces: Faces) = if (doubleSided) faces else Faces(front = faces.front)
    fun name(side: Side) = if (side == Side.FRONT) type.first else checkNotNull(second)
    fun initialTurns(width: Int, height: Int): Int = when {
        width == height || size.width == size.height -> 0
        (width > height) != (size.width > size.height) -> 1
        else -> 0
    }
}

internal fun Double.cardNumber() = String.format(Locale.ROOT, "%.2f", this)

internal data class CustomCard(
    val width: String = identityCard.width.cardNumber(),
    val height: String = identityCard.height.cardNumber(),
    val doubleSided: Boolean = true,
    val lastValid: CardSize = identityCard
) {
    private fun parsed(w: String, h: String): CardSize? {
        fun positive(v: String) = v.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
        return CardSize(positive(w) ?: return null, positive(h) ?: return null)
    }
    val valid get() = parsed(width, height) != null

    fun edit(isWidth: Boolean, raw: String): CustomCard {
        // Bounded input length prevents absurd pastes; allow empty, ".", ".5" and "5.".
        if (raw.length > 64 || !DECIMAL.matches(raw)) return this
        val w = if (isWidth) raw else width
        val h = if (isWidth) height else raw
        return copy(width = w, height = h, lastValid = parsed(w, h) ?: lastValid)
    }

    fun swap() = if (!valid) this else copy(width = height, height = width, lastValid = CardSize(lastValid.height, lastValid.width))
    private companion object { val DECIMAL = Regex("[0-9]*(\\.[0-9]{0,2})?") }
}
