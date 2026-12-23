package com.yuanbao.liverec;

/**
 * 1→4 主流程的动作前置条件判断（纯 Java，无 Android 依赖，便于离线验证）。
 *
 * 1 解析真实地址：流程起点，无前置条件
 * 2 填入真实地址：不可在录制中修改地址
 * 3 开始录制   ：要求未在录制，且地址已填且合法
 * 4 停止并封口 ：要求正在录制
 *
 * 返回 null 表示条件满足、动作可执行；否则返回面向用户的具体原因。
 */
public final class StepGuard {

    private StepGuard() { }

    /** 地址合法性：返回 null 表示可用，否则返回具体原因。 */
    public static String urlProblem(String u) {
        if (u == null || u.length() == 0)
            return "还未填入真实地址，请先执行 1 解析真实地址、再执行 2 填入真实地址";
        if (u.indexOf(' ') >= 0 || u.indexOf('\n') >= 0 || u.indexOf('\t') >= 0)
            return "地址含空白字符，请从解析页重新复制（步骤 1→2）";
        if (!u.startsWith("http://") && !u.startsWith("https://"))
            return "地址需以 http:// 或 https:// 开头，请先执行 1 解析并复制 HLS / FLV 地址";
        if (u.length() < 12)
            return "地址不完整，请重新复制（步骤 1→2）";
        return null;
    }

    public static String problem(int step, boolean recording, String url) {
        switch (step) {
            case 1:
                return null;
            case 2:
                return recording ? "正在录制中，请先执行 4 停止并封口，再修改地址" : null;
            case 3:
                if (recording) return "已有录制任务在进行中，请先执行 4 停止并封口";
                return urlProblem(url);
            case 4:
                return recording ? null : "当前没有录制任务，请先执行 3 开始录制";
            default:
                return null;
        }
    }
}
