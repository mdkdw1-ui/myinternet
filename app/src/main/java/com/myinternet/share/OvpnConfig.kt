package com.myinternet.share

/**
 * `.ovpn` 설정 파서·검증기 (v1.24 임시 OpenVPN).
 *
 * VPNGate 가 내려주는 OpenVPN 설정(Base64)을 디코딩한 원문을 검증하고,
 * 실제 엔진(ics-openvpn)에 넘기기 전에 필요한 최소 보정(무료 계정 auth-user-pass)을 한다.
 * Android API 를 쓰지 않으므로 JVM 단위 테스트에서 그대로 검증한다.
 */
data class OvpnRemote(
    val host: String,
    val port: Int,
    val proto: String // "tcp" | "udp"
)

data class OvpnConfig(
    val raw: String,
    val remotes: List<OvpnRemote>,
    val dev: String,
    val inlineTags: Set<String>,
    val externalFiles: List<String>,
    val hasAuthUserPass: Boolean,
    val isClient: Boolean,
    val errors: List<String>
) {
    val isValid: Boolean get() = errors.isEmpty()
    val primaryRemote: OvpnRemote? get() = remotes.firstOrNull()
    val proto: String get() = primaryRemote?.proto ?: "udp"

    /** 목록에 보여 줄 짧은 주소. */
    fun endpointLabel(): String {
        val r = primaryRemote ?: return "-"
        return "${r.host}:${r.port}/${r.proto}"
    }
}

object OvpnConfigParser {
    private val WS = Regex("\\s+")

    private val FILE_TAGS = setOf(
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2",
        "pkcs12", "secret", "crl-verify", "extra-certs", "dh"
    )

    fun normalizeProto(token: String?): String {
        val t = (token ?: "").lowercase()
        return if (t.startsWith("tcp")) "tcp" else "udp"
    }

    fun parse(raw: String): OvpnConfig {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        val inlineTags = linkedSetOf<String>()
        val directives = mutableListOf<List<String>>()
        var currentTag: String? = null

        for (line in text.split('\n')) {
            val t = line.trim()
            if (currentTag != null) {
                if (t.startsWith("</")) currentTag = null
                continue
            }
            if (t.startsWith("<") && t.endsWith(">")) {
                val tag = t.removePrefix("<").substringBefore(">").trim().lowercase()
                if (tag.isNotEmpty()) inlineTags += tag
                if (!t.contains("</")) currentTag = tag
                continue
            }
            if (t.isEmpty() || t.startsWith("#") || t.startsWith(";")) continue
            directives += t.split(WS).filter { it.isNotEmpty() }
        }

        val remotes = mutableListOf<OvpnRemote>()
        val external = linkedSetOf<String>()
        val errors = mutableListOf<String>()
        var topProto = "udp"
        var dev = ""
        var isClient = false
        var hasAuth = inlineTags.contains("auth-user-pass")

        for (tokens in directives) {
            if (tokens.isEmpty()) continue
            val key = tokens[0].lowercase()
            when (key) {
                "proto" -> topProto = normalizeProto(tokens.getOrNull(1))
                "dev" -> dev = tokens.getOrNull(1)?.lowercase().orEmpty()
                "client", "tls-client", "pull" -> isClient = true
                "remote" -> {
                    val host = tokens.getOrNull(1).orEmpty()
                    val portTok = tokens.getOrNull(2)
                    val port = if (portTok == null) 1194 else portTok.toIntOrNull()
                    if (host.isEmpty() || host.contains(',') || port == null || port !in 1..65535) {
                        errors += "remote 형식 오류: ${tokens.joinToString(" ")}"
                    } else {
                        val p = tokens.getOrNull(3)?.let { normalizeProto(it) } ?: topProto
                        remotes += OvpnRemote(host, port, p)
                    }
                }
                "auth-user-pass" -> {
                    hasAuth = true
                    if (tokens.size > 1 && !inlineTags.contains("auth-user-pass")) {
                        external += "auth-user-pass:${tokens[1]}"
                    }
                }
                in FILE_TAGS -> {
                    if (tokens.size > 1 && !inlineTags.contains(key)) {
                        external += "$key:${tokens[1]}"
                    }
                }
            }
        }

        if (text.isBlank()) errors += "설정이 비어 있습니다"
        if (remotes.isEmpty()) errors += "remote 서버가 없습니다"
        if (external.isNotEmpty()) errors += "외부 파일 참조: ${external.joinToString(", ")}"
        if (dev.isNotEmpty() && !dev.startsWith("tun")) errors += "dev=$dev (tun만 지원)"
        if (!isClient) errors += "client 지시어가 없습니다"
        if (!inlineTags.contains("ca")) errors += "인증서(ca)가 인라인으로 없습니다"

        return OvpnConfig(
            raw = text,
            remotes = remotes,
            dev = dev.ifEmpty { "tun" },
            inlineTags = inlineTags,
            externalFiles = external.toList(),
            hasAuthUserPass = hasAuth,
            isClient = isClient,
            errors = errors.distinct()
        )
    }

    /** VPNGate 무료 서버 공통 계정(아이디 vpn / 비밀번호 vpn). */
    const val VPNGATE_USER = "vpn"
    const val VPNGATE_PASS = "vpn"

    /**
     * ics-openvpn ConfigParser 에 넘길 설정 원문을 만든다.
     * VPNGate 설정은 `#auth-user-pass` 가 주석 처리되어 있어, 무료 계정을 인라인으로 채워 넣는다.
     * 이미 활성 auth-user-pass 지시어·인라인 블록이 있으면 중복 추가하지 않는다(멱등).
     */
    fun prepareForEngine(
        raw: String,
        username: String = VPNGATE_USER,
        password: String = VPNGATE_PASS
    ): String {
        val nl = raw.replace("\r\n", "\n").replace('\r', '\n')
        val hasDirective = Regex("(?m)^\\s*auth-user-pass(?:\\s+[^\\n<]*)?\\s*$", RegexOption.IGNORE_CASE)
            .containsMatchIn(nl)
        val hasBlock = Regex("(?is)<auth-user-pass>.*?</auth-user-pass>").containsMatchIn(nl)

        val sb = StringBuilder(nl)
        if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
        if (!hasDirective) sb.append("auth-user-pass\n")
        if (!hasBlock) {
            sb.append("<auth-user-pass>\n")
                .append(username).append('\n')
                .append(password).append('\n')
                .append("</auth-user-pass>\n")
        }
        return sb.toString()
    }
}
