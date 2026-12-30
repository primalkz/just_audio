package com.ryanheise.just_audio;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import androidx.annotation.NonNull;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel.MethodCallHandler;
import io.flutter.plugin.common.MethodChannel.Result;
import java.util.HashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;

public class MainMethodCallHandler implements MethodCallHandler {

    private final Context applicationContext;
    private final BinaryMessenger messenger;

    private final Map<String, AudioPlayer> players = new HashMap<>();

    public MainMethodCallHandler(Context applicationContext,
            BinaryMessenger messenger) {
        this.applicationContext = applicationContext;
        this.messenger = messenger;
    }

    @Override
    public void onMethodCall(MethodCall call, @NonNull Result result) {
        switch (call.method) {
        case "init": {
            String id = call.argument("id");
            if (players.containsKey(id)) {
                result.error("Platform player " + id + " already exists", null, null);
                break;
            }
            List<Object> rawAudioEffects = call.argument("androidAudioEffects");
            players.put(
                id,
                new AudioPlayer(
                    applicationContext,
                    messenger,
                    id,
                    call.argument("audioLoadConfiguration"),
                    rawAudioEffects,
                    call.argument("androidAudioOffloadPreferences"),
                    call.argument("androidOffloadSchedulingEnabled"),
		    call.argument("useLazyPreparation")
                )
            );
            result.success(null);
            break;
        }
        case "disposePlayer": {
            String id = call.argument("id");
            AudioPlayer player = players.get(id);
            if (player != null) {
                player.dispose();
                players.remove(id);
            }
            result.success(new HashMap<String, Object>());
            break;
        }
        case "disposeAllPlayers": {
            dispose();
            result.success(new HashMap<String, Object>());
            break;
        }
        case "setEqualizer": {
            EqualizerEngine.set(call.arguments());
            result.success(null);
            break;
        }
        case "setBitPerfect": {
            setBitPerfect((Boolean) call.arguments());
            result.success(null);
            break;
        }
        case "usbInfo": {
            result.success(UsbOutput.info(applicationContext));
            break;
        }
        default:
            result.notImplemented();
            break;
        }
    }

    private final AudioDeviceCallback plugged = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] devices) {
            changed(devices);
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) {
            changed(devices);
        }

        private void changed(AudioDeviceInfo[] devices) {
            for (AudioDeviceInfo device : devices) {
                if (!UsbOutput.isUsb(device)) continue;
                reopen();
                return;
            }
        }
    };

    void setBitPerfect(boolean on) {
        on &= UsbOutput.SUPPORTED;
        if (UsbOutput.wanted == on) return;
        UsbOutput.wanted = on;
        AudioManager manager = (AudioManager) applicationContext.getSystemService(Context.AUDIO_SERVICE);
        if (on) {
            manager.registerAudioDeviceCallback(plugged, null);
        } else {
            manager.unregisterAudioDeviceCallback(plugged);
            reopen();
        }
    }

    private void reopen() {
        for (AudioPlayer player : players.values()) player.reopenOutput();
    }

    void dispose() {
        for (AudioPlayer player : new ArrayList<AudioPlayer>(players.values())) {
            player.dispose();
        }
        players.clear();
    }
}
