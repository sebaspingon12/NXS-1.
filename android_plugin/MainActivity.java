package com.losmedanos.brote2d;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WifiLobbyPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
