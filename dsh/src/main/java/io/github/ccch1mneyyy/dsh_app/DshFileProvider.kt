package io.github.ccch1mneyyy.dsh_app

import androidx.core.content.FileProvider

/**
 * DSH 专用的 FileProvider 子类。
 *
 * Legado 宿主自己也声明了 androidx.core.content.FileProvider，两个同名 provider
 * 在 Manifest 合并时会因 authorities / meta-data 不同直接报错。换成不同的类名
 * 即可让两者并存：authority 仍是 ${dshAppId}.files，分享路径仍是 dsh_file_paths，
 * 上游 DSH 的代码无需改动。
 */
class DshFileProvider : FileProvider()
