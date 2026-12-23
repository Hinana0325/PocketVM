package dev.pocketvm.core.model

/**
 * 固件自己给出的「引导走不下去」的结论。
 *
 * [BootStage] 只回答「走到哪一步」，答不了「为什么停在这」。真机上最常见的
 * 停摆是固件挨个试启动项都失败：QEMU 进程活着、看门狗判 HEALTHY、VNC 黑屏、
 * 概览只写「正在加载引导程序」——从外面看和「正在慢慢加载」一模一样。唯一
 * 说清真相的是串口，而串口要导诊断包才看得到。
 *
 * 这里把串口尾部的结论句抽成一条人话，直接上屏。[key] 稳定，用于去重与进
 * AgentFeed；文案区分「为什么」（超时 / 空盘 / 说不清），因为处置完全不同。
 */
data class BootHint(
    val key: String,
    val label: String,
    val detail: String,
)
