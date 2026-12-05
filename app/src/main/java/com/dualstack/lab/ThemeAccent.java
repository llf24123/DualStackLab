package com.dualstack.lab;

/** The first five entries keep their original settings and backup indices. */
enum ThemeAccent {
    JADE("墨绿", 0xff167d68, 0xff6cd4bc, R.style.AccentJadeDay, R.style.AccentJadeNight),
    BLUE("蓝色", 0xff1e67c8, 0xff7db4ff, R.style.AccentBlueDay, R.style.AccentBlueNight),
    PLUM("紫色", 0xff71459a, 0xffcbb1ee, R.style.AccentPlumDay, R.style.AccentPlumNight),
    TEA("茶色", 0xff8a5a2b, 0xffe5bd88, R.style.AccentTeaDay, R.style.AccentTeaNight),
    GRAPHITE("石墨", 0xff4c5c68, 0xffbcc4cc, R.style.AccentGraphiteDay, R.style.AccentGraphiteNight),
    CYAN("青瓷", 0xff087f8c, 0xff59dde8, R.style.AccentCyanDay, R.style.AccentCyanNight),
    CORAL("珊瑚", 0xffc44747, 0xffff9292, R.style.AccentCoralDay, R.style.AccentCoralNight),
    AMBER("琥珀", 0xffa46300, 0xffffc36b, R.style.AccentAmberDay, R.style.AccentAmberNight),
    INDIGO("靛蓝", 0xff4f46b5, 0xffaaa5ff, R.style.AccentIndigoDay, R.style.AccentIndigoNight),
    LIME("青柠", 0xff4d7c0f, 0xffb7e27a, R.style.AccentLimeDay, R.style.AccentLimeNight),
    ROSE("玫红", 0xffb83280, 0xffff9bd1, R.style.AccentRoseDay, R.style.AccentRoseNight),
    SKY("晴空蓝", 0xff0369a1, 0xff7dd3fc, R.style.AccentSkyDay, R.style.AccentSkyNight);

    private static final ThemeAccent[] PRESETS = values();
    final String title;
    private final int day, night, dayOverlay, nightOverlay;

    ThemeAccent(String title, int day, int night, int dayOverlay, int nightOverlay) {
        this.title = title;
        this.day = day;
        this.night = night;
        this.dayOverlay = dayOverlay;
        this.nightOverlay = nightOverlay;
    }

    static int count() { return PRESETS.length; }
    static ThemeAccent at(int index) { return index >= 0 && index < count() ? PRESETS[index] : null; }
    static String title(int index) {
        ThemeAccent preset = at(index);
        return preset == null ? "跟随材质" : preset.title;
    }
    int color(boolean dark) { return dark ? night : day; }
    int overlay(boolean dark) { return dark ? nightOverlay : dayOverlay; }
}
