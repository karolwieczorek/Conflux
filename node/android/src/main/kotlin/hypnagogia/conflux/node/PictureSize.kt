package hypnagogia.conflux.node

/** The size of the picture for a screen, in pixels. */
data class PictureSize(val width: Int, val height: Int) {
    companion object {
        private const val STEPS = 32

        /**
         * The largest picture in the shape of a screen of [width] by [height]
         * that the encoder takes, and no larger than the screen. [step] is what
         * both sides have to be a multiple of. Null when no size will do.
         */
        fun fit(width: Int, height: Int, step: Int, supported: (Int, Int) -> Boolean): PictureSize? {
            for (part in STEPS downTo 1) {
                val size = PictureSize(width * part / STEPS / step * step, height * part / STEPS / step * step)
                if (size.width > 0 && size.height > 0 && supported(size.width, size.height)) return size
            }
            return null
        }
    }
}
