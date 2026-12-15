package com.openminis.app.offload

/**
 * [W2-43] First [max] chars of a board StringBuilder, without materialising
 * the whole board.
 *
 * The synthesis/review/gate prompts took `board.toString().take(9000)`: a full
 * copy of a board that can be hundreds of KB, discarded down to 9 KB — three
 * times per batch. `StringBuilder.substring` builds only the requested prefix.
 */
internal fun boardPreview(board: StringBuilder, max: Int = 9_000): String =
    if (board.length <= max) board.toString() else board.substring(0, max)
