package br.com.imvuradar.app

object Config {
    const val API = "https://api.imvu.com"
    const val WS = "wss://wss-imq.imvu.com/streaming/imvu_pre"
    const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    // repositorio de releases (publico) usado pelo auto-update
    const val UPDATE_REPO = "ronilsondesouza045-beep/imvu-radar"
    const val GITHUB_LATEST = "https://api.github.com/repos/$UPDATE_REPO/releases/latest"

    const val PREFS = "imvu_radar_prefs"
    const val KEY_USER = "enc_user"
    const val KEY_PASS = "enc_pass"
    const val KEY_UPDATE = "update_checked_at"
    const val notif_channelId = "radar_monitor"
    const val NOTIF_ID = 4711

    /**
     * Conta padrao embutida: o app conecta sozinho, sem pedir nada ao usuario.
     * A interface NUNCA mostra essa identidade (nem nick, nem cid).
     * Para usar outra conta: Ajustes > Conta.
     */
    const val DEFAULT_USER = "tropinha1"
    const val DEFAULT_PASS = "14182131jh"

    // Conta do bot Guardiao (aba Bot): mesma conta do site, fica na sala quando ativado
    const val BOT_USER = "tropinha2"
    const val BOT_PASS = "14182131jh"

    // NVIDIA NIM (cerebro do Guardiao): endpoint compativel com OpenAI
    const val NVIDIA_URL = "https://integrate.api.nvidia.com/v1/chat/completions"
    const val NVIDIA_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b"
    const val NVIDIA_API_KEY = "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"
}
