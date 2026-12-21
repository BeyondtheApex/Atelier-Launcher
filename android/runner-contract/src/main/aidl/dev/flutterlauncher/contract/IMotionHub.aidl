package dev.flutterlauncher.contract;
import dev.flutterlauncher.contract.IMotionClient;

oneway interface IMotionHub {
    void configure(IMotionClient client, int type, long generation, int periodUs, boolean adaptive);
    void consumed(IMotionClient client, int type, long generation);
    void release(IMotionClient client);
}
