package com.example.wordsearchsolver

import android.content.Context

/** Stores grid size and screen regions (as % of the screen) so they can be tuned per game. */
object Config {
private const val PREFS = "solver_config"

val DEFAULTS: Map<String, Float> = linkedMapOf(
"auto" to 1f,
"autoplay" to 0f,
"rows" to 6f,
"cols" to 6f,
"grid_left" to 4f,
"grid_top" to 31f,
"grid_width" to 92f,
"grid_height" to 46f,
"words_left" to 5f,
"words_top" to 20f,
"words_width" to 90f,
"words_height" to 10f
)

fun get(ctx: Context, key: String): Float =
ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
.getFloat(key, DEFAULTS.getValue(key))

fun set(ctx: Context, key: String, value: Float) {
ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
.edit().putFloat(key, value).apply()
}
}
