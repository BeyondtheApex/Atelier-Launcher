package dev.flutterlauncher.contract;

oneway interface IMotionClient {
    void state(int type, long generation, int periodUs, String reason, int owners);
    void sample(int type, long generation, long timestampNs, int accuracy, in float[] values);
}
