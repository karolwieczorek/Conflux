package hypnagogia.conflux.quest

/** The size of a monitor panel in metres. */
data class PanelSize(val width: Float, val height: Float) {
    companion object {
        private const val WIDE = 9f / 16f

        /**
         * The panel for a picture whose height is [aspect] times its width,
         * where [widthM] is the width of a monitor panel in the settings.
         *
         * A picture that is as wide as it is tall or wider gets that width, and
         * its height follows. An upright one, such as the screen of a phone,
         * would stand several metres tall that way. It gets the height of a
         * 16:9 monitor of that width instead, and its width follows.
         */
        fun of(widthM: Float, aspect: Float): PanelSize =
            if (aspect <= 1f) PanelSize(widthM, widthM * aspect) else PanelSize(widthM * WIDE / aspect, widthM * WIDE)
    }
}
