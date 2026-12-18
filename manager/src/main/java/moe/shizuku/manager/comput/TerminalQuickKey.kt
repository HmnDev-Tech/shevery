package moe.shizuku.manager.comput

/** PTY input: confirmation characters and Enter are independent key presses. */
internal enum class TerminalQuickKey(val label: String, val sequence: String) {
    YES("Y", "Y"),
    NO("N", "N"),
    ENTER("Enter", "\r")
}
