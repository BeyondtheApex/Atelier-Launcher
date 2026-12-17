package dev.flutterlauncher.contract;
import dev.flutterlauncher.contract.RunnerResources;

oneway interface IResourceResult {
    void onSample(in RunnerResources sample);
    void onProtocolMismatch(int supportedVersion);
}
