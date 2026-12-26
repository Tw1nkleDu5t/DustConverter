package com.stardust.musicconverter;

/** Turns a human intent ("帮我整理好") into a concrete, reviewable conversion plan. */
final class IntentPresets {
    static final class Preset {
        public final String title;
        public final String subtitle;
        public final String badge;
        public final SmartOrganizer.Plan plan;

        Preset(String title, String subtitle, String badge, SmartOrganizer.Plan plan) {
            this.title = title;
            this.subtitle = subtitle;
            this.badge = badge;
            this.plan = plan;
        }
    }

    static Preset[] all() {
        SmartOrganizer.Plan p1 = new SmartOrganizer.Plan();
        p1.mode = 1;
        p1.template = "{artist} - {title}";
        p1.customLabel = "音乐库";

        SmartOrganizer.Plan p2 = new SmartOrganizer.Plan();
        p2.mode = 0;
        p2.smartName = false;
        p2.customLabel = "源文件所在目录";

        SmartOrganizer.Plan p3 = new SmartOrganizer.Plan();
        p3.mode = 2;
        p3.template = "{artist} - {title}";
        p3.customLabel = "音乐库";

        SmartOrganizer.Plan p4 = new SmartOrganizer.Plan();
        p4.mode = 3;
        p4.template = "{artist} - {title}";
        p4.customLabel = "单目录";

        return new Preset[]{
            new Preset("整理进音乐库", "按歌手 / 专辑自动归档，封面与标签一并写好", "推荐", p1),
            new Preset("原地还原", "仅在原目录还原音频，不改文件名和目录结构", "最保守", p2),
            new Preset("按歌手归档", "每个歌手一个文件夹，适合快速浏览", "清爽", p3),
            new Preset("单目录智能命名", "统一输出到一个目录，自动规范歌名", "简洁", p4)
        };
    }
}
