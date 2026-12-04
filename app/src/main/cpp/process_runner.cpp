#include "ardroid_native.h"
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

namespace ardroid {

ExecProbeResult probeAndRunBinary(
    const std::string& binaryPath,
    const std::vector<std::string>& args,
    const std::vector<std::string>& envVars,
    const std::string& workingDir
) {
    ExecProbeResult res;
    struct stat st{};
    if (::stat(binaryPath.c_str(), &st) != 0) {
        res.errNo = errno;
        res.errorReason = "Binary not found: " + std::string(std::strerror(errno));
        return res;
    }
    res.exists = true;
    res.readable = (::access(binaryPath.c_str(), R_OK) == 0);
    res.executableFlag = (::access(binaryPath.c_str(), X_OK) == 0);

    int pipeFd[2]{-1, -1};
    if (::pipe(pipeFd) != 0) {
        res.errNo = errno;
        res.errorReason = "pipe() failed: " + std::string(std::strerror(errno));
        return res;
    }

    int errPipe[2]{-1, -1};
    if (::pipe(errPipe) != 0) {
        ::close(pipeFd[0]);
        ::close(pipeFd[1]);
        res.errNo = errno;
        res.errorReason = "errPipe() failed: " + std::string(std::strerror(errno));
        return res;
    }
    ::fcntl(errPipe[1], F_SETFD, FD_CLOEXEC);

    pid_t pid = ::fork();
    if (pid < 0) {
        res.errNo = errno;
        res.errorReason = "fork() failed: " + std::string(std::strerror(errno));
        ::close(pipeFd[0]);
        ::close(pipeFd[1]);
        ::close(errPipe[0]);
        ::close(errPipe[1]);
        return res;
    }

    if (pid == 0) {
        ::setpgid(0, 0);
        ::dup2(pipeFd[1], STDOUT_FILENO);
        ::dup2(pipeFd[1], STDERR_FILENO);
        ::close(pipeFd[0]);
        ::close(pipeFd[1]);
        ::close(errPipe[0]);

        if (!workingDir.empty()) {
            ::chdir(workingDir.c_str());
        }

        std::vector<char*> argv;
        argv.push_back(const_cast<char*>(binaryPath.c_str()));
        for (const auto& a : args) {
            argv.push_back(const_cast<char*>(a.c_str()));
        }
        argv.push_back(nullptr);

        std::vector<char*> envp;
        for (const auto& e : envVars) {
            envp.push_back(const_cast<char*>(e.c_str()));
        }
        envp.push_back(nullptr);

        if (envVars.empty()) {
            ::execv(binaryPath.c_str(), argv.data());
        } else {
            ::execve(binaryPath.c_str(), argv.data(), envp.data());
        }

        int childErrno = errno;
        ::write(errPipe[1], &childErrno, sizeof(childErrno));
        ::_exit(127);
    }

    ::close(pipeFd[1]);
    ::close(errPipe[1]);

    int childErrno = 0;
    ssize_t errRead = ::read(errPipe[0], &childErrno, sizeof(childErrno));
    ::close(errPipe[0]);

    char buf[4096];
    ssize_t n = 0;
    while ((n = ::read(pipeFd[0], buf, sizeof(buf))) > 0) {
        res.output.append(buf, static_cast<size_t>(n));
    }
    ::close(pipeFd[0]);

    int status = 0;
    ::waitpid(pid, &status, 0);

    if (errRead == sizeof(childErrno) && childErrno != 0) {
        res.execveSucceeded = false;
        res.errNo = childErrno;
        if (childErrno == EACCES || childErrno == EPERM) {
            res.errorReason = "execve() blocked by Android SELinux W^X / EACCES (" +
                              std::string(std::strerror(childErrno)) +
                              "): API 29+ forbids executing binaries from app_data_file; binaries must live in nativeLibraryDir (jniLibs).";
        } else if (childErrno == ENOEXEC) {
            res.errorReason = "execve() ENOEXEC: binary architecture/ABI does not match this Android device.";
        } else {
            res.errorReason = "execve() failed: " + std::string(std::strerror(childErrno));
        }
        res.exitCode = 127;
        return res;
    }

    res.execveSucceeded = true;
    if (WIFEXITED(status)) {
        res.exitCode = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        res.exitCode = 128 + WTERMSIG(status);
    }
    return res;
}

} // namespace ardroid
