package com.rakib.tappilot

/**
 * AI look sets for everything the AI shows on screen: round button, cursor, touch effects,
 * edge glow, island accent and the activity text. One choice in Settings changes them together.
 * The user's own cursor colour and glow colour (when set) still win over the set.
 * App screens keep their own light/dark look; this only changes the overlays.
 */
object Theme {
    class Pack(
        val id: String,
        val name: String,
        val desc: String,
        /** Flowing colours for the glow and the orb (5). */
        val glow: IntArray,
        /** Dark base of the glass orb. */
        val orbInk: Int,
        /** How strong the orb's shine is (0..1). */
        val orbShine: Float,
        /** Cursor colour, 0 = each AI's own colour. */
        val cursor: Int,
        /** Island colour while the AI works. */
        val islandAccent: Int,
        /** Activity text: background, text, dot. */
        val pillBg: Int,
        val pillFg: Int,
    )

    val GLASS = Pack(
        "glass", "Glass", "Dark glass, soft colours",
        intArrayOf(0xFF8B5CF6.toInt(), 0xFF3B82F6.toInt(), 0xFF2EC4B6.toInt(), 0xFFFF7A59.toInt(), 0xFFEC4899.toInt()),
        0xFF0D0D12.toInt(), 0.30f, 0, 0xFF8193FF.toInt(),
        0xEE141419.toInt(), 0xFFF2F2F5.toInt(),
    )
    val MINIMAL = Pack(
        "minimal", "Minimal", "Black, white and grey",
        intArrayOf(0xFFFFFFFF.toInt(), 0xFFCBD5E1.toInt(), 0xFF94A3B8.toInt(), 0xFFE2E8F0.toInt(), 0xFFF8FAFC.toInt()),
        0xFF111113.toInt(), 0.18f, 0xFFFFFFFF.toInt(), 0xFFE5E7EB.toInt(),
        0xF5FFFFFF.toInt(), 0xFF111113.toInt(),
    )
    val NEON = Pack(
        "neon", "Neon", "Bright cyan, pink and lime",
        intArrayOf(0xFF00E5FF.toInt(), 0xFFFF2BD6.toInt(), 0xFF7CFF4F.toInt(), 0xFF8A5CFF.toInt(), 0xFF00E5FF.toInt()),
        0xFF05030A.toInt(), 0.22f, 0xFF00E5FF.toInt(), 0xFF00E5FF.toInt(),
        0xF205030A.toInt(), 0xFF7DF3FF.toInt(),
    )
    val PASTEL = Pack(
        "pastel", "Pastel", "Soft pink, lilac and mint",
        intArrayOf(0xFFFFB5C5.toInt(), 0xFFC7B8FF.toInt(), 0xFFA8E6CF.toInt(), 0xFFFFD6A5.toInt(), 0xFFB5D8FF.toInt()),
        0xFF2B2838.toInt(), 0.36f, 0xFFB8A6FF.toInt(), 0xFFC7B8FF.toInt(),
        0xF5FFF7FA.toInt(), 0xFF4A3F5C.toInt(),
    )

    /** Order in Settings. Glass is the default (the look before themes). */
    val PACKS = listOf(GLASS, MINIMAL, NEON, PASTEL)

    val current: Pack get() = byId(Prefs.themePack)

    fun byId(id: String): Pack = PACKS.firstOrNull { it.id == id } ?: GLASS

    /** Apply a set: every overlay redraws with it. */
    fun choose(id: String) {
        Prefs.themePack = byId(id).id
        lookChanged()
    }

    /** "Reset colors to theme": drop the user's own cursor and glow colours. */
    fun resetColors() {
        Prefs.cursorColor = 0
        Prefs.glowColor = 0
        lookChanged()
    }

    fun lookChanged() {
        CursorOverlay.lookChanged()
        BubbleOverlay.update()
        ActivityPill.lookChanged()
        IslandOverlay.styleChanged()
    }
}
