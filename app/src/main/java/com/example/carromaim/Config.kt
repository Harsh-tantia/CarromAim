package com.example.carromaim

/** Tunable numbers. Sizes are fractions of the board width. */
object Config {
    const val COIN_R = 0.0215f      // expected coin radius (the app also measures it from the screen)
    const val STRIKER_R = 0.028f
    const val POCKET_R = 0.030f     // pocket radius
    const val BASELINE = 0.125f     // striker baseline distance from bottom edge
    const val SIDE = 0.17f          // striker slides between SIDE and 1-SIDE of the width

    const val BLACK_MAX = 60        // pocket finder: brightest channel below this = dark
    const val EDGE_MIN = 100f       // coin finder: minimum edge strength
    const val SUPPORT_MIN = 0.6f    // coin finder: share of the circle outline that must be visible
    const val INTERIOR_MIN = 35f    // coin finder: coin must differ from the board colour by this much
}
