// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

internal val REGEX_DIGITS_1_30 = Regex("[0-9]{1,30}")
internal val REGEX_DIGITS_6_30 = Regex("[0-9]{6,30}")
internal val REGEX_DIGITS_1_25 = Regex("[0-9]{1,25}")
internal val REGEX_DIGITS_1_24 = Regex("[0-9]{1,24}")
internal val REGEX_DIGITS_1_19 = Regex("[0-9]{1,19}")
internal val REGEX_POS_DIGITS_1_30 = Regex("[1-9][0-9]{0,29}")
internal val REGEX_SLUG = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
internal val REGEX_FILTER_ID = Regex("[a-zA-Z0-9_-]{1,80}")
