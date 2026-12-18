package dev.flutterlauncher.contract;
import android.os.Bundle;
import dev.flutterlauncher.contract.IResourceResult;
import dev.flutterlauncher.contract.IDartRun;
import android.os.ParcelFileDescriptor;
import dev.flutterlauncher.contract.DraftBuildInputs;

interface IRunner {
    const int PROTOCOL_VERSION = 70;
    const int INVALID_HISTORY = 8;
    const int STORAGE_FULL = 9;
    const int MAX_PROJECT_ZIP_BYTES = 629145600;
    const int CANDIDATE_CODE = 1;
    const int CANDIDATE_ASSETS = 2;
    const int BUILD_LOG = 3;
    String latestBuildLog(int protocolVersion, String project);
    @nullable ParcelFileDescriptor openBuildFile(int protocolVersion, String project, String build, boolean aot, int member);
    oneway void sampleResources(int protocolVersion, IResourceResult result);
    const int LIST = 1;
    const int READ = 2;
    const int SEARCH = 3;
    oneway void readBuiltin(int protocolVersion, int operation, String path, String after,
            String query, int limit, boolean revisions, in ParcelFileDescriptor reply);
    const int MAX_AOT_BYTES = 536870912;
    const int LOCALIZATIONS = 1;
    const int FRONTEND = 2;
    const int SNAPSHOT = 3;
    const int LOG_BYTES = 4;
    const int ARTIFACT = 5;
    const int MAX_LOG_BYTES = 16777216;
    oneway void compileProject(int protocolVersion, String project, String build, boolean aot, int sourceBytes, String entry,
            in ParcelFileDescriptor sources, in ParcelFileDescriptor reply);
    const int PUB = 6;
    oneway void solvePackages(int protocolVersion, String operation, String packageName, String constraint,
            in ParcelFileDescriptor metadata, in ParcelFileDescriptor reply);
    oneway void clearSourceCache(int protocolVersion, IResourceResult result);
    oneway void startResident(int protocolVersion, int slot, String project, String session, String revision, String entry,
            int sourceBytes, in ParcelFileDescriptor sources, in ParcelFileDescriptor channel);
    const int PACKAGE_LIST = 1;
    const int PACKAGE_INFO = 2;
    const int PACKAGE_EXPORT = 4;
    const int PACKAGE_IMPORT_STREAM = 5;
    const int PACKAGE_RESTORE_LOCK = 6;
    oneway void packageOperation(int protocolVersion, int operation, String name, String version,
            in @nullable ParcelFileDescriptor archive, in ParcelFileDescriptor reply);
    oneway void exportSdkPackages(int protocolVersion, in String[] names, in ParcelFileDescriptor reply);
    oneway void importProjectDocument(int protocolVersion, in ParcelFileDescriptor document, in ParcelFileDescriptor reply);
    oneway void readDraft(int protocolVersion, String project, int operation, String path, String after,
            String query, int limit, boolean revisions, in ParcelFileDescriptor reply);
    const int REVIEW_SAVE = 1;
    const int REVIEW_LOAD = 2;
    const int REVIEW_DROP = 3;
    oneway void reviewArchive(int protocolVersion, String review, int operation,
            in @nullable ParcelFileDescriptor archive, in ParcelFileDescriptor reply);
    const int DRAFT_CREATE = 1;
    const int DRAFT_REPLACE = 2;
    const int DRAFT_SNAPSHOT = 3;
    const int DRAFT_REMOVE = 4;
    const int DRAFT_IMPORT_HISTORY = 6;
    const int DRAFT_EXPORT_HISTORY = 7;
    const int DRAFT_VALIDATE_HISTORY = 8;
    oneway void draftArchive(int protocolVersion, String project, String revision, int operation,
            in @nullable ParcelFileDescriptor archive, in ParcelFileDescriptor reply);
    ParcelFileDescriptor openRender(int protocolVersion, String project, String generation, String filename);
    void saveRender(int protocolVersion, String project, String generation, String filename, in ParcelFileDescriptor source);
    String draftGeneration(int protocolVersion, String project);
    oneway void workspaceChange(int protocolVersion, String project, String operation,
            in ParcelFileDescriptor arguments, in ParcelFileDescriptor reply);
    ParcelFileDescriptor freezeDraft(int protocolVersion, String project, String generation, boolean template);
    DraftBuildInputs captureBuildInputs(int protocolVersion, String project, in byte[] compilerPrefix,
            String localizationCompiler, boolean includeArchive);
    IDartRun startDart(int protocolVersion, String project, @nullable String path, @nullable String source,
            in String[] arguments, String id, String caller, String mode, IBinder owner);
    String listDart(int protocolVersion, @nullable String project, @nullable String caller);
    @nullable IDartRun findDart(int protocolVersion, String id, @nullable String project, @nullable String caller);
    void setDartLimit(int protocolVersion, int limit);
    Bundle openLinkFiles(int protocolVersion, String project, String generation, String ticket);
    void closeLinkFiles(int protocolVersion, String ticket);
}
