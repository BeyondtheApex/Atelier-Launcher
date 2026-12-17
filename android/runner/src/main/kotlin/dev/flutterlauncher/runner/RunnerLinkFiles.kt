package dev.flutterlauncher.runner

import android.os.Bundle
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.home.SharedSources
import dev.flutterlauncher.home.WorkspaceFiles
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import java.nio.file.CopyOption
import java.nio.file.LinkOption
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.net.InetSocketAddress
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.UUID

/** Called by the signed Home service. Only the loopback tunnel can reach this server. */
internal object RunnerLinkFiles {
    private data class Listener(val project: String, val server: SshServer)
    private val listeners = mutableMapOf<String, Listener>()
    private val key by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair() }
    private val random = SecureRandom()

    @Synchronized fun open(project: String, root: Path, ticket: String): Bundle {
        require(UUID.fromString(ticket).toString() == ticket && ticket !in listeners)
        if (listeners.size >= 4) throw HostError("busy", "Close an existing desktop mount first")
        SharedSources.walk(root).use { paths -> paths.forEach { _ -> } }
        val files = WorkspaceFiles(root)
        fun local(path: Path): Path {
            val relative = path.toAbsolutePath().normalize().toString().trimStart('/')
            return try { files.resolve(relative, true) }
            catch (_: Exception) { throw AccessDeniedException(relative) }
        }
        fun protect(path: Path) {
            val actual = local(path)
            if (actual == root || Files.isSymbolicLink(actual) ||
                (actual == root.resolve("packages") && Files.isDirectory(actual) &&
                    Files.newDirectoryStream(actual).use { paths -> paths.any(Files::isSymbolicLink) }))
                throw AccessDeniedException(path.toString())
        }
        val access = object : SftpFileSystemAccessor {
            override fun resolveLocalFilePath(subsystem: SftpSubsystemProxy, dir: Path, remote: String): Path {
                val path = super.resolveLocalFilePath(subsystem, dir, remote).normalize()
                local(path)
                return path
            }

            // Present managed directories as folders to clients using lstat and READDIR.
            override fun readFileAttributes(subsystem: SftpSubsystemProxy, file: Path, view: String,
                                            vararg options: LinkOption): MutableMap<String, *> {
                val path = local(file)
                return if (SharedSources.managed(root, path)) Files.readAttributes(path, view)
                    else super.readFileAttributes(subsystem, file, view, *options)
            }

            override fun resolveLinkTarget(subsystem: SftpSubsystemProxy, link: Path): String =
                throw AccessDeniedException(link.toString())
        }
        val secret = android.util.Base64.encodeToString(ByteArray(32).also(random::nextBytes),
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(key)
            userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE)
            passwordAuthenticator = org.apache.sshd.server.auth.password.PasswordAuthenticator { user, password, _ ->
                user == "workspace" && MessageDigest.isEqual(secret.toByteArray(), password.toByteArray())
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            fileSystemFactory = VirtualFileSystemFactory(root)
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().withFileSystemAccessor(access).build().apply {
                addSftpEventListener(object : SftpEventListener {
                    override fun removing(session: ServerSession, path: Path, directory: Boolean) = protect(path)
                    override fun moving(session: ServerSession, source: Path, target: Path, options: Collection<CopyOption>) {
                        protect(source)
                        protect(target)
                    }
                    override fun linking(session: ServerSession, source: Path, target: Path, symLink: Boolean) {
                        throw AccessDeniedException(source.toString())
                    }
                })
            })
            CoreModuleProperties.AUTH_TIMEOUT.set(this, Duration.ofSeconds(10))
            CoreModuleProperties.IDLE_TIMEOUT.set(this, Duration.ofSeconds(35))
        }
        try {
            server.start()
            val port = (server.boundAddresses.single() as InetSocketAddress).port
            listeners[ticket] = Listener(project, server)
            return Bundle().apply {
                putInt("port", port)
                putString("secret", secret)
                putString("fingerprint", KeyUtils.getFingerPrint(key.public))
            }
        } catch (failure: Exception) {
            runCatching { server.stop(true) }
            throw failure
        }
    }

    @Synchronized fun close(ticket: String) {
        listeners.remove(ticket)?.server?.stop(true)
    }

    @Synchronized fun closeProject(project: String) =
        listeners.filterValues { it.project == project }.keys.toList().forEach(::close)

    @Synchronized fun closeAll() = listeners.keys.toList().forEach(::close)
}
