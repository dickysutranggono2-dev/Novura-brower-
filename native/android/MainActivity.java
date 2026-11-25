package com.nevra.browser;

import android.content.Intent;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(NevraWebPlugin.class);
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // Teruskan hasil pilih file (upload / KYC) ke plugin WebView.
        // Dipanggil juga oleh Capacitor kalau ia yang meneruskan, tapi plugin
        // menjaga supaya callback tidak dipanggil dua kali (cek null).
        try { NevraWebPlugin.onActivityResult(requestCode, resultCode, data); } catch (Exception ignored) {}
    }

    @Override
    public void onBackPressed() {
        if (!NevraWebPlugin.goBackIfPossible()) {
            super.onBackPressed();
        }
    }
}
