package com.dualstack.lab;

import android.os.Bundle;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;

public class LabActivity extends ComponentActivity {
    private boolean appliedDark;
    private String appliedMode;
    private IconStyle appliedIcons;
    private int appliedAccent;
    private int[] palette;
    private PersonalWallpaper.Style appliedPersonal;
    @Override public void onCreate(Bundle saved) {
        Ui.configure(this);
        applyNativeTheme();appliedIcons=Ui.fileIcons;appliedAccent=Ui.accentIndex;
        appliedPersonal=Ui.personal; appliedDark = Ui.dark; appliedMode=Ui.themeMode(this); palette = Ui.palette();
        super.onCreate(saved);
        RootShell.configure(FileManagerSettings.prefs(this).getString("su", "su"));
        RootAccess.setAutomatic(FileManagerSettings.prefs(this).getBoolean("root", true));
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { handleBack(); }
        });
    }

    protected void handleBack() { finish(); }
    private void applyNativeTheme() {
        int theme = Ui.material.activityTheme(Ui.dark);
        setTheme(theme);
        // Reapply defaults when the accent is changed back to Follow material.
        getTheme().applyStyle(theme, true);
        applyAccent(getTheme());
    }
    static void applyAccent(android.content.res.Resources.Theme theme) {
        ThemeAccent preset = ThemeAccent.at(Ui.accentIndex);
        if (preset != null) theme.applyStyle(preset.overlay(Ui.dark), true);
    }
    @Override protected void onResume() {
        super.onResume(); applyAppearance();
    }
    final void applyAppearance() {
        Ui.configure(this);
        String mode=Ui.themeMode(this);
        boolean modeChanged=!mode.equals(appliedMode); appliedMode=mode;
        boolean iconsChanged=appliedIcons!=Ui.fileIcons,accentChanged=appliedAccent!=Ui.accentIndex;
        appliedIcons=Ui.fileIcons;appliedAccent=Ui.accentIndex;
        boolean personalChanged = !Ui.personal.equals(appliedPersonal);
        appliedPersonal = Ui.personal;
        if (palette != null && (!java.util.Arrays.equals(palette, Ui.palette()) || accentChanged || personalChanged)) {
            applyNativeTheme();
            Ui.updateTheme(this, palette); appliedDark=Ui.dark; palette=Ui.palette(); onPaletteChanged();
        } else if(modeChanged||iconsChanged) onPaletteChanged();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (appliedDark != Ui.isDark(this)) {
            applyAppearance();
        }
    }
    protected void onPaletteChanged() { }
}
