package com.rise.sound;

interface IAudioEngine {
    String diagnostics();
    String startRoute(int targetUid);
    String enqueuePcm(in byte[] pcm, int source);
    void setVolumes(float voiceGain, float mediaGain);
    void stopRoute();
}
