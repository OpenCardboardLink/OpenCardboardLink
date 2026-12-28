package org.opencardboardlink

enum class Action { UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, ROTATE }

/** Grid navigation for the menu: returns the new selection. */
fun moveSelection(selected: Int, action: Action, count: Int, columns: Int = 3): Int = when (action) {
    Action.LEFT -> selected - 1
    Action.RIGHT -> selected + 1
    Action.UP -> selected - columns
    Action.DOWN -> selected + columns
    else -> selected
}.coerceIn(0, maxOf(count - 1, 0))
