package moe.shizuku.manager.comput

/** The bundled rish client is launched on the same PTY as the Termux Bash session. */
internal object EmbeddedRish {
    const val UID_2000_FLAG = "--shevery-comput-uid-2000"

    fun isShellUid(uid: Int): Boolean = uid == 2000

    fun shellArguments(autoRish: Boolean, bash: String, rish: String): Array<String> =
        if (autoRish) {
            // Do not source user startup files twice or replace the PTY with a remote shell.
            // Even a failed connection falls back to the real, unprivileged Bash.
            arrayOf(
                "--noprofile", "--norc", "-i", "-c",
                "\"\$1\" || printf '\\nShevery rish exited with an error. Returning to Termux.\\n'; exec \"\$0\" --login -i",
                bash, rish
            )
        } else {
            arrayOf("--login", "-i")
        }
}
