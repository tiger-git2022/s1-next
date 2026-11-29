package me.ykrank.s1next.widget.waf

import java.io.IOException

/**
 * Fork（tiger-git2022）：论坛返回 WAF/ESA 人机验证页，但当前未能完成验证（用户取消、后台无法弹窗或重试仍未通过）。
 */
class WafVerificationException(message: String) : IOException(message)
