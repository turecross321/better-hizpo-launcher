package dev.hizpo.aa.ipc;

oneway interface IAaCallback {
    void onStateChanged(String state, String stage, String error, String localBtName, String phoneName, boolean uiVisible);
    void onMicStateChanged(boolean active, float level);
    void onAudioSpectrum(in float[] bands);
    void onExitToHome();
}
