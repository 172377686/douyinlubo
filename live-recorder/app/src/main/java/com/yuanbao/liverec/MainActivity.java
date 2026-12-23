package com.yuanbao.liverec;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.net.Uri;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;

public class MainActivity extends Activity {

    private static final int REQ_PERM = 100;
    private static final String PREFS = "hlsrec";
    private static final String PARSE_SITE_URL = "https://ynvan.com/douyin-live-stream";

    static final String ACTION_STATUS = "com.yuanbao.liverec.STATUS";
    static final String EXTRA_MSG = "msg";
    static final String EXTRA_RECORDING = "recording";

    private EditText urlEdit;
    private EditText refererEdit;
    private EditText uaEdit;
    private EditText cookieEdit;
    private TextView statusView;
    private Button startBtn;
    private Button stopBtn;
    private boolean recording = false;
    private boolean receiverRegistered = false;
    private Spinner addrSpinner;
    private ArrayAdapter<String> addrAdapter;
    private ArrayList<String> addresses = new ArrayList<String>();

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            try {
                String msg = i.getStringExtra(EXTRA_MSG);
                if (msg != null && msg.length() > 0) {
                    statusView.setText(msg);
                }
                recording = i.getBooleanExtra(EXTRA_RECORDING, false);
                syncButtons();
            } catch (Throwable ignored) { }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        InsetsHelper.apply(this, findViewById(R.id.root_scroll), true);

        urlEdit = findViewById(R.id.url);
        refererEdit = findViewById(R.id.referer);
        uaEdit = findViewById(R.id.ua);
        cookieEdit = findViewById(R.id.cookie);
        statusView = findViewById(R.id.status);
        startBtn = findViewById(R.id.start);
        stopBtn = findViewById(R.id.stop);

        IntentFilter filter = new IntentFilter(ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        receiverRegistered = true;

        addrSpinner = findViewById(R.id.addrbook);
        loadAddresses();
        addrAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, addresses);
        addrAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        addrSpinner.setAdapter(addrAdapter);
        addrSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View v,
                                       int pos, long id) {
                String s = addresses.get(pos);
                if (!s.equals(getString(R.string.addr_book))) urlEdit.setText(s);
            }
            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        Button pasteBtn = findViewById(R.id.paste);
        pasteBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (!guard(2)) return;
                try {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm == null || cm.getPrimaryClip() == null
                            || cm.getPrimaryClip().getItemCount() <= 0) {
                        statusView.setText("步骤 2 未满足条件：剪贴板为空，请先在解析页复制 HLS / FLV 地址（步骤 1）");
                        return;
                    }
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).getText();
                    String u = (t == null) ? "" : t.toString().trim();
                    String problem = StepGuard.urlProblem(u);
                    if (problem != null) {
                        statusView.setText("步骤 2 未满足条件：剪贴板内容不是有效地址 —— " + problem);
                        return;
                    }
                    urlEdit.setText(u);
                    statusView.setText("已从剪贴板填入真实地址，可执行 3 开始录制");
                } catch (Exception e) {
                    statusView.setText("步骤 2 未满足条件：剪贴板不可用（"
                            + e.getClass().getSimpleName() + "），可手动粘贴到地址框");
                }
            }
        });

        Button saveAddrBtn = findViewById(R.id.saveaddr);
        saveAddrBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (!guard(2)) return;
                String u = urlEdit.getText().toString().trim();
                String problem = StepGuard.urlProblem(u);
                if (problem != null) {
                    statusView.setText("步骤 2 未满足条件：地址簿需要有效地址 —— " + problem);
                    return;
                }
                if (!addresses.contains(u)) {
                    addresses.add(u);
                    saveAddresses();
                    addrAdapter.notifyDataSetChanged();
                    addrSpinner.setSelection(addresses.size() - 1);
                    statusView.setText("已存入地址簿");
                } else {
                    statusView.setText("地址簿中已存在");
                }
            }
        });

        Button webBtn = findViewById(R.id.openweb);
        webBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (!guard(1)) return;
                if (recording) {
                    statusView.setText("当前正在录制中（步骤 3 已进行）；网页仅用于查看，改地址请先执行 4 停止并封口");
                }
                try {
                    Intent i = new Intent(MainActivity.this, WebActivity.class);
                    i.putExtra(WebActivity.EXTRA_URL, PARSE_SITE_URL);
                    i.putExtra(WebActivity.EXTRA_TITLE, getString(R.string.web_title));
                    startActivity(i);
                } catch (Throwable t) {
                    statusView.setText("打开站内网页失败：" + t.getClass().getSimpleName());
                }
            }
        });

        Button keepBtn = findViewById(R.id.keepalive);
        keepBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                openBatterySettings();
            }
        });

        Button logBtn = findViewById(R.id.changelog);
        logBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                try {
                    startActivity(new Intent(MainActivity.this, ChangelogActivity.class));
                } catch (Throwable t) {
                    statusView.setText("打开更新说明失败：" + t.getClass().getSimpleName());
                }
            }
        });

        startBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                begin();
            }
        });
        stopBtn.setOnClickListener(new Button.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (!guard(4)) return;
                try {
                    Intent s = new Intent(MainActivity.this, HlsRecordService.class);
                    s.setAction(HlsRecordService.ACTION_STOP);
                    startService(s);
                } catch (Throwable t) {
                    statusView.setText("步骤 4 未能执行：" + t.getClass().getSimpleName() + " " + t.getMessage());
                }
            }
        });
        syncButtons();
    }

    private void syncButtons() {
        // 主流程 3/4 按钮始终可点击：不满足条件时由 guard() 在状态栏明确告知原因，
        // 而不是用 setEnabled(false) 静默屏蔽掉点击
        startBtn.setEnabled(true);
        stopBtn.setEnabled(true);
        boolean locked = recording;
        urlEdit.setEnabled(!locked);
        refererEdit.setEnabled(!locked);
        uaEdit.setEnabled(!locked);
        cookieEdit.setEnabled(!locked);
    }

    // ---------- 1→4 顺序守卫 ----------

    /** 统一守卫入口：不通过时状态栏给出带步骤号的提示，并返回 false 阻止动作。 */
    private boolean guard(int step) {
        String problem = StepGuard.problem(step, recording,
                urlEdit.getText().toString().trim());
        if (problem == null) return true;
        statusView.setText("步骤 " + step + " 未满足条件：" + problem);
        return false;
    }

    private void begin() {
        if (!guard(3)) return;
        String url = urlEdit.getText().toString().trim();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
        }
        String keepHint = "";
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                keepHint = "（未加电池优化白名单，建议点「后台保活设置」）";
            }
        }
        statusView.setText("正在启动录制服务…" + keepHint);
        Intent s = new Intent(this, HlsRecordService.class);
        s.setAction(HlsRecordService.ACTION_START);
        s.putExtra(HlsRecordService.EXTRA_URL, url);
        s.putExtra(HlsRecordService.EXTRA_REFERER, refererEdit.getText().toString().trim());
        s.putExtra(HlsRecordService.EXTRA_UA, uaEdit.getText().toString().trim());
        s.putExtra(HlsRecordService.EXTRA_COOKIE, cookieEdit.getText().toString().trim());
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(s);
            } else {
                startService(s);
            }
        } catch (Throwable t) {
            statusView.setText("无法启动服务：" + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    /** 引导把本应用加入电池优化白名单，减少长录制被系统冻结/杀掉的概率。 */
    private void openBatterySettings() {
        if (Build.VERSION.SDK_INT < 23) {
            statusView.setText("此系统版本无需电池优化设置");
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
            statusView.setText("已加入电池优化白名单，后台录制更稳");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
            statusView.setText("请在系统弹窗中允许忽略电池优化");
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                statusView.setText("此设备不支持电池优化设置，请在系统设置中手动关闭本应用的电池优化");
            }
        }
    }

    private void loadAddresses() {
        addresses.clear();
        addresses.add(getString(R.string.addr_book));
        String s = getSharedPreferences(PREFS, MODE_PRIVATE).getString("addrs", "");
        if (s.length() > 0) {
            String[] parts = s.split("\n");
            for (String p : parts) {
                if (p.length() > 0 && !addresses.contains(p)) addresses.add(p);
            }
        }
    }

    private void saveAddresses() {
        StringBuilder sb = new StringBuilder();
        for (String a : addresses) {
            if (a.equals(getString(R.string.addr_book))) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(a);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("addrs", sb.toString()).apply();
    }

    @Override
    protected void onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        }
        super.onDestroy();
    }
}
