package com.dualstack.lab;

import android.app.*;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.*;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.Locale;

public final class PersonalAppearanceDialog extends DialogFragment {
    static final int PICK = 47;
    static final String BACKGROUND = "自定义背景图片", HAZE = "背景朦胧度", INK = "主题文字颜色";
    private int value;
    private String file;
    private View preview;
    private TextView amount, example;
    private EditText hex;
    private final SeekBar[] channels = new SeekBar[3];
    private boolean updating;
    private final Runnable paintPreview = () -> {
        if (preview != null && getActivity() != null && !file.isEmpty())
            preview.setBackground(PersonalWallpaper.preview(getActivity(), file, value));
    };

    static void show(SettingsActivity host, String kind) {
        if(host.getFragmentManager().isStateSaved() || host.getFragmentManager().findFragmentByTag("custom-appearance")!=null)return;
        PersonalAppearanceDialog dialog=new PersonalAppearanceDialog();
        Bundle args=new Bundle(); args.putString("kind",kind); dialog.setArguments(args);
        dialog.show(host.getFragmentManager(),"custom-appearance");
    }
    @Override public Dialog onCreateDialog(Bundle state) {
        SettingsActivity a=(SettingsActivity)getActivity();
        String kind=getArguments().getString("kind");
        file=PersonalWallpaper.saved(a);
        var prefs=PersonalWallpaper.prefs(a);
        var builder=MaterialDialogs.builder(a).setTitle(kind).setNegativeButton("取消",null);
        if (BACKGROUND.equals(kind)) {
            String[] choices=file.isEmpty()?new String[]{"不使用背景图片","选择图片…"}
                    :new String[]{"不使用背景图片","使用上次选择的图片","更换图片…"};
            int selected=!file.isEmpty()&&prefs.getBoolean(PersonalWallpaper.ENABLED,false)?1:0;
            return builder.setSingleChoiceItems(choices,selected,(d,n)->{
                d.dismiss();
                if(n==choices.length-1) pick(a);
                else prefs.edit().putBoolean(PersonalWallpaper.ENABLED,n==1).apply();
            }).create();
        }
        LinearLayout body=SettingsDesign.form(a);
        ScrollView scroll=new ScrollView(a); scroll.addView(body);
        builder.setView(scroll);
        if(HAZE.equals(kind)){
            value=state==null?PersonalWallpaper.haze(a):state.getInt("value");
            if(!file.isEmpty()){
                preview=new View(a);preview.setContentDescription("背景朦胧效果预览");
                body.addView(preview,new LinearLayout.LayoutParams(-1,Ui.dp(a,124)));paintPreview.run();
            }
            amount=Ui.text(a,value+"%",15,Ui.TEXT);body.addView(amount);
            SeekBar slider=new SeekBar(a); slider.setMax(100);slider.setProgress(value);slider.setContentDescription(HAZE);
            body.addView(slider,new LinearLayout.LayoutParams(-1,Ui.dp(a,48)));
            listen(slider,n->{value=n;amount.setText(a.getString(R.string.haze_percent, n));if(preview!=null){preview.removeCallbacks(paintPreview);preview.postDelayed(paintPreview,90);}});
            return builder.setPositiveButton("应用",(d,n)->prefs.edit().putInt(PersonalWallpaper.HAZE,value).apply()).create();
        }
        value=state==null?prefs.getInt(PersonalWallpaper.INK,Ui.material.tones(false).text()):state.getInt("value");
        example=Ui.text(a,"界面文字预览",18,value);example.setGravity(Gravity.CENTER);
        example.setBackground(Ui.background(Ui.material.tones(false).surface(),Ui.dp(a,10)));
        body.addView(example,new LinearLayout.LayoutParams(-1,Ui.dp(a,52)));
        int[] colors={0xff17232d,0xffffffff,0xff485764,0xff8c4a34,0xff9b2940,0xff995f13,
                0xff19624c,0xff086876,0xff1452a3,0xff5743a3,0xff8b407c,0xffbe6193};
        for(int row=0;row<3;row++){
            LinearLayout strip=Ui.row(a);body.addView(strip);
            for(int j=0;j<4;j++){
                int color=colors[row*4+j];FrameLayout hit=new FrameLayout(a);View dot=new View(a);
                GradientDrawable circle=Ui.background(color,Ui.dp(a,16));circle.setStroke(Ui.dp(a,1),0xff8b9193);dot.setBackground(circle);
                hit.addView(dot,new FrameLayout.LayoutParams(Ui.dp(a,27),Ui.dp(a,27),Gravity.CENTER));
                hit.setContentDescription("选择颜色 "+format(color));hit.setFocusable(true);hit.setOnClickListener(v->setColor(color,true));
                strip.addView(hit,new LinearLayout.LayoutParams(0,Ui.dp(a,48),1));
            }
        }
        hex=Ui.input(a,"#RRGGBB");hex.setSingleLine();hex.setContentDescription("十六进制颜色");hex.setImeOptions(EditorInfo.IME_ACTION_DONE);
        hex.setFilters(new InputFilter[]{new InputFilter.LengthFilter(7)});body.addView(hex);
        String[] labels={"红","绿","蓝"};
        for(int i=0;i<3;i++){
            final int shift=(2-i)*8;LinearLayout line=Ui.row(a);body.addView(line);line.addView(Ui.text(a,labels[i],14,Ui.TEXT));
            SeekBar channel=new SeekBar(a);channel.setContentDescription(labels[i]+"色分量");channel.setMax(255);channels[i]=channel;
            line.addView(channel,new LinearLayout.LayoutParams(0,Ui.dp(a,48),1));
            listen(channel,n->{if(!updating)setColor((value&~(255<<shift))|(n<<shift),true);});
        }
        setColor(value,true);
        hex.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                if(updating)return;Integer color=parse(s.toString());
                if(color!=null)setColor(color,false);
                if(getDialog() instanceof AlertDialog dialog && dialog.getButton(AlertDialog.BUTTON_POSITIVE)!=null)dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(color!=null);
            }
            public void afterTextChanged(Editable e){}
        });
        return builder.setPositiveButton("应用",(d,n)->prefs.edit().putInt(PersonalWallpaper.INK,value).apply())
                .setNeutralButton("跟随主题",(d,n)->prefs.edit().remove(PersonalWallpaper.INK).apply()).create();
    }
    @Override public void onSaveInstanceState(Bundle state){super.onSaveInstanceState(state);state.putInt("value",value);}
    @Override public void onDestroyView(){if(preview!=null)preview.removeCallbacks(paintPreview);preview=null;super.onDestroyView();}
    private static void pick(Activity a){
        Intent action=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        try { a.startActivityForResult(action,PICK); }
        catch(ActivityNotFoundException noDocuments){
            try { a.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),PICK); }
            catch(ActivityNotFoundException noPicker){Tasks.toast(a,"系统没有可用的图片选择器");}
        }
    }
    static String format(int color){return String.format(Locale.ROOT,"#%06X",color&0xffffff);}
    private static Integer parse(String s){
        if(!s.matches("#?[0-9a-fA-F]{6}"))return null;
        return Color.parseColor(s.charAt(0)=='#'?s:"#"+s);
    }
    private void setColor(int c,boolean writeHex){
        updating=true;value=c;example.setTextColor(c);
        for(int i=0;i<3;i++)channels[i].setProgress((c>>((2-i)*8))&255);
        if(writeHex){hex.setText(format(c));hex.setSelection(hex.length());}
        if(getDialog() instanceof AlertDialog dialog && dialog.getButton(AlertDialog.BUTTON_POSITIVE)!=null)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
        updating=false;
    }
    private static void listen(SeekBar seek,java.util.function.IntConsumer change){
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar v,int progress,boolean fromUser){change.accept(progress);}
            public void onStartTrackingTouch(SeekBar v){}public void onStopTrackingTouch(SeekBar v){}
        });
    }
}
