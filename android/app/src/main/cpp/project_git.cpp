#include <jni.h>
#include <git2.h>
#include <memory>
#include <algorithm>
#include <map>
#include <string>
#include <vector>
#include <stdexcept>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>

namespace {
using std::string;
using std::to_string;
using Args = std::vector<string>;

void check(int result) {
    if (result >= 0) return;
    auto e = git_error_last();
    throw std::runtime_error(e && e->message ? e->message : "Git operation failed");
}

template<class T, void (*release)(T*)>
struct Handle {
    T *p = nullptr;
    ~Handle() { release(p); }
    Handle() = default;
    Handle(const Handle&) = delete;
    operator T*() const { return p; }
};
#define OWN(type, name) Handle<git_##type, git_##type##_free> name
string oid(const git_oid *id) { return id ? git_oid_tostr_s(id) : ""; }

struct Connection {
    string user, secret, pin, hint;
    bool used = false;
    git_remote_callbacks callbacks() {
        git_remote_callbacks c = GIT_REMOTE_CALLBACKS_INIT;
        c.payload = this;
        c.credentials = [](git_credential **out, const char *, const char *login, unsigned types, void *payload) -> int {
            auto &a = *static_cast<Connection*>(payload);
            if (types == GIT_CREDENTIAL_USERNAME) return git_credential_username_new(out, login ? login : "git");
            if (a.used || a.secret.empty()) return GIT_EAUTH;
            a.used = true;
            if (types & GIT_CREDENTIAL_SSH_MEMORY)
                return git_credential_ssh_key_memory_new(out, login ? login : "git", nullptr, a.secret.c_str(), nullptr);
            if (types & GIT_CREDENTIAL_USERPASS_PLAINTEXT)
                return git_credential_userpass_plaintext_new(out, a.user.c_str(), a.secret.c_str());
            return GIT_EAUTH;
        };
        c.certificate_check = [](git_cert *cert, int valid, const char *, void *payload) -> int {
            if (cert->cert_type != GIT_CERT_HOSTKEY_LIBSSH2) return valid ? 0 : GIT_ECERTIFICATE;
            auto &a = *static_cast<Connection*>(payload);
            auto key = reinterpret_cast<git_cert_hostkey*>(cert);
            if (!(key->type & GIT_CERT_SSH_SHA256)) return GIT_ECERTIFICATE;
            string hash;
            for (unsigned char b : key->hash_sha256) {
                hash += "0123456789abcdef"[b >> 4];
                hash += "0123456789abcdef"[b & 15];
            }
            if (hash == a.pin) return 0;
            a.hint = a.pin.empty() ? "pin " + hash : "host-key-changed";
            return GIT_ECERTIFICATE;
        };
        c.push_update_reference = [](const char *, const char *error, void *payload) -> int {
            if (error) static_cast<Connection*>(payload)->hint = error;
            return 0;
        };
        c.transfer_progress = [](const git_indexer_progress *progress, void *) -> int {
            return progress->received_bytes > 512ULL * 1024 * 1024 ? GIT_EUSER : 0;
        };
        return c;
    }
    void finish(int result) {
        if (!hint.empty()) throw std::runtime_error(hint);
        if (result == GIT_EAUTH) throw std::runtime_error("auth");
        check(result);
    }
};

// Only ordinary files are admitted into a fresh staging directory. No checkout
// filters, external submodules, links, or repository metadata enter the runner.
struct Export {
    git_repository *repo;
    string root;
    size_t count = 0, bytes = 0;
    void write(git_tree *tree, const string &dir, int depth) {
        if (depth > 64) throw std::runtime_error("tree");
        for (size_t i = 0; i < git_tree_entrycount(tree); ++i) {
            const auto *entry = git_tree_entry_byindex(tree, i);
            string name = git_tree_entry_name(entry);
            if (++count > 50000 || name.empty() || name == "." || name == ".." ||
                !strcasecmp(name.c_str(), ".git") || name.find_first_of("/\\") != string::npos)
                throw std::runtime_error("tree");
            auto path = dir + "/" + name;
            auto mode = git_tree_entry_filemode(entry);
            if (mode == GIT_FILEMODE_TREE) {
                OWN(tree, child);
                check(git_tree_lookup(&child.p, repo, git_tree_entry_id(entry)));
                if (mkdir(path.c_str(), 0700)) throw std::runtime_error("tree");
                write(child, path, depth + 1);
                continue;
            }
            if (mode != GIT_FILEMODE_BLOB && mode != GIT_FILEMODE_BLOB_EXECUTABLE)
                throw std::runtime_error("tree");
            OWN(odb, db);
            check(git_repository_odb(&db.p, repo));
            size_t length;
            git_object_t type;
            check(git_odb_read_header(&length, &type, db, git_tree_entry_id(entry)));
            if (type != GIT_OBJECT_BLOB || length > (512ULL << 20) - bytes) throw std::runtime_error("tree");
            bytes += length;
            OWN(blob, blob);
            check(git_blob_lookup(&blob.p, repo, git_tree_entry_id(entry)));
            int fd = open(path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
            if (fd < 0) throw std::runtime_error("tree");
            auto written = ::write(fd, git_blob_rawcontent(blob), length);
            if (close(fd) || written != static_cast<ssize_t>(length)) throw std::runtime_error("tree");
        }
    }
};

string changes(git_repository *repo, git_tree *before, git_tree *after) {
    git_diff_options options = GIT_DIFF_OPTIONS_INIT;
    options.max_size = 1024 * 1024;
    OWN(diff, diff);
    check(git_diff_tree_to_tree(&diff.p, repo, before, after, &options));
    string out;
    for (size_t i = 0; i < git_diff_num_deltas(diff); ++i) {
        const auto *d = git_diff_get_delta(diff, i);
        out += git_diff_status_char(d->status);
        out += d->new_file.path;
        out += '\0';
        if (out.size() > 2000000) out += "…";
        else {
            OWN(patch, patch);
            check(git_patch_from_diff(&patch.p, diff, i));
            if (!patch.p || (d->flags & GIT_DIFF_FLAG_BINARY)) out += "binary";
            else {
                git_buf buf = GIT_BUF_INIT;
                check(git_patch_to_buf(&buf, patch));
                out.append(buf.ptr, std::min<size_t>(buf.size, 200000));
                if (buf.size > 200000) out += "\n…";
                git_buf_dispose(&buf);
            }
        }
        out += '\0';
    }
    return out;
}

void lookup(git_commit **result, git_repository *repo, const string &hash) {
    git_oid id;
    check(git_oid_fromstr(&id, hash.c_str()));
    check(git_commit_lookup(result, repo, &id));
}

string activeRemote(git_repository *repo) {
    OWN(config, cfg);
    check(git_repository_config(&cfg.p, repo));
    git_buf name = GIT_BUF_INIT;
    int code = git_config_get_string_buf(&name, cfg, "launcher.remote");
    if (code == GIT_ENOTFOUND) return "origin";
    check(code);
    string result(name.ptr);
    git_buf_dispose(&name);
    return result;
}

void readTree(git_index *index, git_tree *tree) {
    if (tree) check(git_index_read_tree(index, tree));
    else check(git_index_clear(index));
}

void loadTree(git_tree **tree, git_repository *repo, const string &hash) {
    git_oid id;
    check(git_oid_fromstr(&id, hash.c_str()));
    check(git_tree_lookup(tree, repo, &id));
}

string writeTree(git_index *index, git_repository *repo) {
    git_oid id;
    check(git_index_write_tree_to(&id, index, repo));
    return oid(&id);
}

void copyEntry(git_index *index, git_tree *tree, const char *path) {
    OWN(tree_entry, entry);
    int rc = tree ? git_tree_entry_bypath(&entry.p, tree, path) : GIT_ENOTFOUND;
    if (rc == GIT_ENOTFOUND) {
        int removed = git_index_remove_bypath(index, path);
        if (removed != GIT_ENOTFOUND) check(removed);
        return;
    }
    check(rc);
    git_index_entry item{};
    item.path = path;
    item.mode = git_tree_entry_filemode(entry);
    item.id = *git_tree_entry_id(entry);
    check(git_index_add(index, &item));
}

string mergeTrees(git_repository *repo, git_tree *ancestor, git_tree *ours, git_tree *theirs) {
    OWN(index, merged);
    check(git_merge_trees(&merged.p, repo, ancestor, ours, theirs, nullptr));
    if (git_index_has_conflicts(merged)) throw std::runtime_error("stash-conflict");
    return writeTree(merged, repo);
}

// A standard two-parent Git stash. The worktree includes visible new files.
// Publication of refs/stash is deferred until the runner accepts the replacement.
string makeStash(git_repository *repo, git_commit *base, git_tree *staged, git_tree *work, const string &message) {
    OWN(signature, sig);
    check(git_signature_now(&sig.p, "Launcher", "launcher@localhost"));
    git_oid stagedId, result;
    const git_commit *parents[] = {base, nullptr};
    check(git_commit_create(&stagedId, repo, nullptr, sig, sig, nullptr, "index", staged, 1, parents));
    OWN(commit, indexCommit);
    check(git_commit_lookup(&indexCommit.p, repo, &stagedId));
    parents[1] = indexCommit;
    check(git_commit_create(&result, repo, nullptr, sig, sig, nullptr, message.c_str(), work, 2, parents));
    return oid(&result);
}

string perform(const Args &a) {
    static const int initialized = git_libgit2_init();
    check(initialized);
    auto &op = a.at(0);
    auto path = a.at(1).c_str();
    OWN(repository, repo);
    if (op == "init") {
        git_repository_init_options opts = GIT_REPOSITORY_INIT_OPTIONS_INIT;
        opts.flags = GIT_REPOSITORY_INIT_MKPATH | GIT_REPOSITORY_INIT_NO_REINIT;
        opts.initial_head = a.at(2).c_str();
        check(git_repository_init_ext(&repo.p, path, &opts));
        return "";
    }
    if (op == "clone" || op == "fetch" || op == "push") {
        Connection connection{a.at(4), a.at(5), a.at(6)};
        check(git_libgit2_opts(GIT_OPT_SET_SERVER_CONNECT_TIMEOUT, 15000));
        check(git_libgit2_opts(GIT_OPT_SET_SERVER_TIMEOUT, 60000));
        if (!a.at(7).empty())
            check(git_libgit2_opts(GIT_OPT_SET_SSL_CERT_LOCATIONS, a.at(7).c_str(), nullptr));
        git_fetch_options fetch = GIT_FETCH_OPTIONS_INIT;
        fetch.follow_redirects = GIT_REMOTE_REDIRECT_NONE;
        fetch.callbacks = connection.callbacks();
        fetch.prune = GIT_FETCH_PRUNE;
        if (op == "clone") {
            git_clone_options opts = GIT_CLONE_OPTIONS_INIT;
            opts.checkout_opts.checkout_strategy = GIT_CHECKOUT_NONE;
            opts.checkout_branch = a[3].empty() ? nullptr : a[3].c_str();
            opts.fetch_opts = fetch;
            connection.finish(git_clone(&repo.p, a[2].c_str(), path, &opts));
            return "";
        }
        check(git_repository_open(&repo.p, path));
        OWN(remote, remote);
        check(git_remote_lookup(&remote.p, repo, activeRemote(repo).c_str()));
        if (a[2] != git_remote_url(remote)) throw std::runtime_error("stale");
        if (op == "fetch") connection.finish(git_remote_fetch(remote, nullptr, &fetch, nullptr));
        else {
            git_push_options opts = GIT_PUSH_OPTIONS_INIT;
            opts.follow_redirects = GIT_REMOTE_REDIRECT_NONE;
            opts.callbacks = connection.callbacks();
            string ref = "refs/heads/" + a[3];
            string spec = ref + ":" + ref;
            char *value = spec.data();
            git_strarray refs{&value, 1};
            connection.finish(git_remote_push(remote, &refs, &opts));
        }
        return "";
    }
    check(git_repository_open_ext(&repo.p, path, GIT_REPOSITORY_OPEN_NO_SEARCH, nullptr));
    OWN(reference, symbolic);
    check(git_reference_lookup(&symbolic.p, repo, "HEAD"));
    const char *target = git_reference_symbolic_target(symbolic);
    if (!target || strncmp(target, "refs/heads/", 11)) throw std::runtime_error("branch");
    string branch = target + 11;
    string active = activeRemote(repo);
    if (op == "select") {
        OWN(remote, selected);
        check(git_remote_lookup(&selected.p, repo, a.at(2).c_str()));
        OWN(config, cfg);
        check(git_repository_config(&cfg.p, repo));
        check(git_config_set_string(cfg, "launcher.remote", a[2].c_str()));
        return "";
    }
    string tracking = "refs/remotes/" + active + "/" + branch;
    git_oid localId, remoteId;
    int local = git_reference_name_to_id(&localId, repo, target);
    int remote = git_reference_name_to_id(&remoteId, repo, tracking.c_str());
    if (local != GIT_ENOTFOUND) check(local);
    if (remote != GIT_ENOTFOUND) check(remote);
    string head = local ? "" : oid(&localId);
    string tip = remote ? "" : oid(&remoteId);
    if (op == "info" || op == "remote") {
        OWN(remote, origin);
        string selected = op == "remote" ? a.at(3) : active;
        int found = git_remote_lookup(&origin.p, repo, selected.c_str());
        if (found != GIT_ENOTFOUND) check(found);
        string url = found ? "" : git_remote_url(origin);
        if (op == "remote") {
            if (url != a.at(2)) {
                if (!found) check(git_remote_delete(repo, selected.c_str()));
                if (!a[2].empty()) {
                    OWN(remote, created);
                    check(git_remote_create(&created.p, repo, selected.c_str(), a[2].c_str()));
                }
            }
            OWN(config, cfg);
            check(git_repository_config(&cfg.p, repo));
            check(git_config_set_string(cfg, "launcher.remote", selected.c_str()));
            return "";
        }
        size_t ahead = 0, behind = 0;
        if (!local && !remote) check(git_graph_ahead_behind(&ahead, &behind, repo, &localId, &remoteId));
        string output = branch + '\0' + url + '\0' + head + '\0' + tip + '\0' + to_string(ahead) + '\0' + to_string(behind) + '\0' + active;
        git_strarray entries{};
        check(git_remote_list(&entries, repo));
        for (size_t i = 0; i < entries.count; ++i) output += string(1, '\0') + entries.strings[i];
        git_strarray_dispose(&entries);
        return output;
    }
    if (op == "advance") {
        if (head == a.at(3)) return "";
        if (head != a.at(2) || tip != a.at(5) || local || remote) throw std::runtime_error("stale");
        OWN(commit, next);
        lookup(&next.p, repo, a.at(3));
        const auto *nextId = git_commit_id(next);
        if (git_graph_descendant_of(repo, nextId, &localId) != 1 ||
            (tip != a[3] && git_graph_descendant_of(repo, nextId, &remoteId) != 1)) throw std::runtime_error("stale");
        OWN(index, saved);
        check(git_repository_index(&saved.p, repo));
        // Fast-forward is allowed only with a clean index. Rebuild it from the new HEAD.
        if (access(git_index_path(saved), F_OK) == 0 && writeTree(saved, repo) != a.at(4)) throw std::runtime_error("stale");
        if (unlink(git_index_path(saved)) && errno != ENOENT) throw std::runtime_error("index");
        OWN(reference, updated);
        check(git_reference_create_matching(&updated.p, repo, target, nextId, 1, &localId, "Sync"));
        return "";
    }
    if (op == "merge" || op == "conflicts" || op == "side") {
        if (local || remote || head != a.at(2) || tip != a.at(3)) throw std::runtime_error("stale");
        OWN(commit, ours);
        OWN(commit, theirs);
        lookup(&ours.p, repo, head);
        lookup(&theirs.p, repo, tip);
        OWN(index, merged);
        git_merge_options opts = GIT_MERGE_OPTIONS_INIT;
        opts.flags &= ~GIT_MERGE_FIND_RENAMES;
        check(git_merge_commits(&merged.p, repo, ours, theirs, &opts));
        OWN(index_conflict_iterator, iter);
        check(git_index_conflict_iterator_new(&iter.p, merged));
        const git_index_entry *ancestor, *left, *right;
        Args paths;
        string output;
        for (;;) {
            int rc = git_index_conflict_next(&ancestor, &left, &right, iter);
            if (rc == GIT_ITEROVER) break;
            check(rc);
            string path = (left ? left : right)->path;
            paths.push_back(path);
            output += path + '\0';
            if (op == "side" && path == a.at(4)) {
                auto entry = a.at(5) == "ours" ? left : a[5] == "theirs" ? right : ancestor;
                if (!entry) return "deleted";
                OWN(blob, blob);
                check(git_blob_lookup(&blob.p, repo, &entry->id));
                if (git_blob_is_binary(blob) || git_blob_rawsize(blob) > 1024 * 1024) return "binary";
                return "text:" + string(static_cast<const char*>(git_blob_rawcontent(blob)), git_blob_rawsize(blob));
            }
        }
        if (op == "conflicts") return output;
        if (op == "side" || a.size() != 7 + 3 * paths.size()) throw std::runtime_error("stale");
        for (size_t i = 0; i < paths.size(); ++i) {
            auto pos = 7 + 3 * i;
            auto path = paths[i].c_str();
            if (paths[i] != a.at(pos)) throw std::runtime_error("stale");
            check(git_index_conflict_get(&ancestor, &left, &right, merged, path));
            auto choice = a.at(pos+1);
            auto chosen = choice == "theirs" ? right : left;
            git_index_entry item{};
            if (chosen) item = *chosen;
            else if (right) item = *right;
            item.flags = 0;
            item.flags_extended = 0;
            item.path = path;
            if (choice == "text") {
                auto &body = a.at(pos+2);
                check(git_blob_create_from_buffer(&item.id, repo, body.data(), body.size()));
                item.mode = GIT_FILEMODE_BLOB;
            } else if (choice != "ours" && choice != "theirs") throw std::runtime_error("stale");
            check(git_index_conflict_remove(merged, path));
            if (chosen || choice == "text") check(git_index_add(merged, &item));
        }
        OWN(tree, result);
        loadTree(&result.p, repo, writeTree(merged, repo));
        OWN(signature, sig);
        check(git_signature_now(&sig.p, a.at(4).c_str(), a.at(5).c_str()));
        const git_commit *parents[] = {ours, theirs};
        git_oid mergedId;
        check(git_commit_create(&mergedId, repo, nullptr, sig, sig, nullptr, a.at(6).c_str(), result, 2, parents));
        return oid(&mergedId);
    }
    if (op == "shelves" || op == "drop") {
        OWN(reflog, log);
        check(git_reflog_read(&log.p, repo, "refs/stash"));
        string list;
        for (size_t i = 0; i < git_reflog_entrycount(log); ++i) {
            auto row = git_reflog_entry_byindex(log, i);
            string hash = oid(git_reflog_entry_id_new(row));
            if (op == "drop" && hash == a.at(2)) {
                check(git_stash_drop(repo, i));
                return "";
            }
            list += hash + '\0' + git_reflog_entry_message(row) + '\0';
        }
        if (op == "drop") throw std::runtime_error("stale");
        return list;
    }
    if (op == "history") {
        if (head.empty()) return "";
        OWN(revwalk, walk);
        check(git_revwalk_new(&walk.p, repo));
        check(git_revwalk_sorting(walk, GIT_SORT_TOPOLOGICAL | GIT_SORT_TIME));
        check(git_revwalk_push_head(walk));
        std::map<string, string> labels;
        OWN(branch_iterator, branches);
        check(git_branch_iterator_new(&branches.p, repo, GIT_BRANCH_ALL));
        for (;;) {
            OWN(reference, ref);
            git_branch_t kind;
            int rc = git_branch_next(&ref.p, &kind, branches);
            if (rc == GIT_ITEROVER) break;
            check(rc);
            auto value = git_reference_target(ref);
            if (!value) continue;
            auto &label = labels[oid(value)];
            if (!label.empty()) label += " · ";
            label += git_reference_shorthand(ref);
            check(git_revwalk_push(walk, value));
        }
        git_oid id;
        string output;
        int limit = std::stoi(a.at(2));
        for (int i = 0; i < limit; i++) {
            int code = git_revwalk_next(&id, walk);
            if (code == GIT_ITEROVER) break;
            check(code);
            OWN(commit, commit);
            check(git_commit_lookup(&commit.p, repo, &id));
            string parents;
            for (unsigned j = 0; j < git_commit_parentcount(commit); ++j) {
                if (j) parents += " ";
                parents += oid(git_commit_parent_id(commit, j));
            }
            output += oid(&id) + '\0' + git_commit_author(commit)->name + '\0'
                + to_string(git_commit_time(commit)) + '\0' + string(git_commit_summary(commit)).substr(0, 512) + '\0'
                + parents + '\0' + labels[oid(&id)] + '\0';
        }
        return output;
    }
    OWN(commit, current);
    OWN(tree, base);
    if (op == "tree-diff") {
        OWN(tree, after);
        loadTree(&base.p, repo, a.at(2));
        loadTree(&after.p, repo, a.at(3));
        return changes(repo, base, after);
    }
    if (op == "unpin-trees") {
        for (size_t i = 3; i < 5; ++i) {
            OWN(reference, pin);
            auto name = "refs/launcher/checkpoints/" + a.at(2) + (i == 3 ? "/index" : "/work");
            int status = git_reference_lookup(&pin.p, repo, name.c_str());
            if (status == GIT_ENOTFOUND) continue;
            check(status);
            auto target = git_reference_target(pin);
            if (!target || oid(target) != a.at(i)) throw std::runtime_error("checkpoint changed");
            check(git_reference_delete(pin));
        }
        return "";
    }
    if (op == "pin-trees") {
        // Private refs retain both trees across garbage collection without touching HEAD or the index.
        for (size_t i = 3; i < 5; ++i) {
            OWN(tree, tree);
            loadTree(&tree.p, repo, a.at(i));
            OWN(reference, pin);
            auto name = "refs/launcher/checkpoints/" + a.at(2) + (i == 3 ? "/index" : "/work");
            check(git_reference_create(&pin.p, repo, name.c_str(), git_tree_id(tree), 0, nullptr));
        }
        return "";
    }
    if (op == "export-tree") {
        loadTree(&base.p, repo, a.at(2));
        Export stage{repo, a.at(3)};
        stage.write(base, stage.root, 0);
        return "";
    }
    if (op == "diff" || op == "export") {
        lookup(&current.p, repo, a.at(2));
        check(git_commit_tree(&base.p, current));
        if (op == "export") {
            Export stage{repo, a.at(3)};
            stage.write(base, stage.root, 0);
            return "";
        }
        OWN(tree, previous);
        if (a.size() > 3 || git_commit_parentcount(current)) {
            OWN(commit, parent);
            if (a.size() > 3) lookup(&parent.p, repo, a[3]);
            else check(git_commit_parent(&parent.p, current, 0));
            check(git_commit_tree(&previous.p, parent));
        }
        return changes(repo, previous, base);
    }
    if (!local) {
        lookup(&current.p, repo, head);
        check(git_commit_tree(&base.p, current));
    }
    if (op == "head-tree") {
        if (a.at(2) != branch || a.at(3) != head) throw std::runtime_error("stale");
        if (base.p) return oid(git_tree_id(base));
        // An unborn branch has no HEAD tree. Materialize the empty tree without writing the real index.
        OWN(index, empty);
        check(git_index_new(&empty.p));
        return writeTree(empty, repo);
    }
    if (op == "scan" || op == "commit" || op == "stage" || op == "unstage" ||
        op == "stash" || op == "restore" || op == "apply" || op == "finish-local" || op == "index") {
        if (op != "index" && op != "finish-local") check(git_repository_set_workdir(repo, a.at(2).c_str(), 0));
        OWN(index, index);
        check(git_repository_index(&index.p, repo));
        check(git_index_set_caps(index, GIT_INDEX_CAPABILITY_NO_FILEMODE));
        if (access(git_index_path(index), F_OK) != 0) readTree(index, base);
        const string stagedId = writeTree(index, repo);
        if (op == "index") return head + ":" + stagedId;
        OWN(tree, staged);
        loadTree(&staged.p, repo, stagedId);
        if (op == "finish-local") {
            OWN(tree, next);
            loadTree(&next.p, repo, a.at(3));
            if (!a.at(4).empty()) {
                OWN(commit, stash);
                lookup(&stash.p, repo, a[4]);
                check(git_reference_ensure_log(repo, "refs/stash"));
                OWN(reference, saved);
                check(git_reference_create(&saved.p, repo, "refs/stash", git_commit_id(stash), 1, git_commit_summary(stash)));
            }
            readTree(index, next);
            check(git_index_write(index));
            return "";
        }
        check(git_ignore_add_rule(repo, "/.launcher/\n/.dart_tool/\n/build/\n/vendor/\n/packages/launcher_sdk/\n"
            "pubspec_overrides.yaml\npubspec.lock\n.env\n.env.*\n*.jks\n*.keystore\n*.pem\n*.p12\n*.key\nlocal.properties\n"));
        check(git_index_update_all(index, nullptr, nullptr, nullptr));
        check(git_index_add_all(index, nullptr, GIT_INDEX_ADD_DEFAULT, nullptr, nullptr));
        const string workId = writeTree(index, repo);
        OWN(tree, work);
        loadTree(&work.p, repo, workId);
        string snapshot = head + ":" + stagedId + ":" + workId;
        if (op == "scan") {
            auto pending = changes(repo, staged, work);
            return snapshot + '\0' + to_string(std::count(pending.begin(), pending.end(), '\0')) + '\0'
                + pending + changes(repo, base, staged);
        }
        if (snapshot != a.at(3)) throw std::runtime_error("stale");
        if (op == "stage" || op == "unstage") {
            git_tree *source = op == "stage" ? work.p : base.p;
            if (a.size() == 4) readTree(index, source);
            else {
                readTree(index, staged);
                for (size_t i = 4; i < a.size(); ++i) copyEntry(index, source, a[i].c_str());
            }
            check(git_index_write(index));
            return "";
        }
        if (op == "restore") {
            if (a.size() == 4) readTree(index, staged);
            else copyEntry(index, staged, a.at(4).c_str());
            return writeTree(index, repo) + ":" + stagedId + ":";
        }
        if (op == "stash" || op == "apply") {
            if (!current.p) throw std::runtime_error("stale");
            string baseId = oid(git_tree_id(base));
            if (op == "stash") {
                if (baseId == stagedId && stagedId == workId) throw std::runtime_error("stale");
                return baseId + ":" + baseId + ":" + makeStash(repo, current, staged, work, a.at(4));
            }
            if (baseId != stagedId || workId != stagedId) throw std::runtime_error("stash-conflict");
            OWN(commit, stash);
            lookup(&stash.p, repo, a.at(4));
            OWN(commit, ancestor);
            OWN(commit, savedIndex);
            check(git_commit_parent(&ancestor.p, stash, 0));
            check(git_commit_parent(&savedIndex.p, stash, 1));
            OWN(tree, from);
            OWN(tree, saved);
            OWN(tree, savedStage);
            check(git_commit_tree(&from.p, ancestor));
            check(git_commit_tree(&saved.p, stash));
            check(git_commit_tree(&savedStage.p, savedIndex));
            return mergeTrees(repo, from, base, saved) + ":" + mergeTrees(repo, from, base, savedStage) + ":";
        }
        if ((base.p && git_oid_equal(git_tree_id(staged), git_tree_id(base))) ||
            (!base.p && git_tree_entrycount(staged) == 0)) throw std::runtime_error("stale");
        OWN(signature, sig);
        check(git_signature_now(&sig.p, a.at(4).c_str(), a.at(5).c_str()));
        git_oid commitId;
        const git_commit *parent = current.p;
        check(git_commit_create(&commitId, repo, "HEAD", sig, sig, nullptr, a.at(6).c_str(),
                                staged, parent ? 1 : 0, &parent));
        return oid(&commitId);
    }
    throw std::runtime_error("Unknown Git operation");
}
} // namespace

// Standard UTF-8, including non-BMP project names and commit messages.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_flutterlauncher_home_GitNative_execute(JNIEnv *env, jobject, jbyteArray request) {
    string input(env->GetArrayLength(request), '\0'), response;
    env->GetByteArrayRegion(request, 0, input.size(), reinterpret_cast<jbyte*>(input.data()));
    try {
        Args args;
        for (size_t start = 0, end;; start = end + 1) {
            end = input.find('\0', start);
            args.emplace_back(input.substr(start, end - start));
            if (end == string::npos) break;
        }
        response = "+" + perform(args);
    } catch (const std::exception &error) {
        response = string("-") + error.what();
    }
    auto result = env->NewByteArray(response.size());
    if (result) env->SetByteArrayRegion(result, 0, response.size(), reinterpret_cast<const jbyte*>(response.data()));
    return result;
}
