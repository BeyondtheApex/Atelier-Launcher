package dev.flutterlauncher.contract;

oneway interface ISensorNotice {
    void state(String state);
    void sample(long cursor, long timestamp, int accuracy, in double[] values);
    void ended();
}
