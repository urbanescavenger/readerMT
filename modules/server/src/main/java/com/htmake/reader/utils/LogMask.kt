package com.htmake.reader.utils

/**
 * 日志脱敏:accessToken / password / token 等敏感值在写日志前替换成 `***`。
 *
 * 服务端仍兼容 `?accessToken=` 查询参数(老客户端),但访问日志/错误日志/请求体日志
 * 不应把明文凭证落盘。同时兼容请求体里 JSON(`"password":"..."`) 与 query/form
 * (`accessToken=...&password=...`) 两种形态。
 */
private val TOKEN_QUERY_REGEX = Regex("(?i)(accessToken=)[^&\\s\"']*")
private val SENSITIVE_FIELD_REGEX =
    Regex("(?i)(\"?(?:accessToken|password|oldPassword|newPassword|token)\"?\\s*[:=]\\s*\"?)([^\"&,\\s}]+)")

fun maskSensitive(text: String): String {
    return text.replace(TOKEN_QUERY_REGEX, "$1***")
        .replace(SENSITIVE_FIELD_REGEX, "$1***")
}
