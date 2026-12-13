#include "test_main.h"
#include "worker_host.h"
#include "worker_proto.h"

#include <condition_variable>
#include <csignal>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

using namespace maameow;

namespace {

struct DummyListener : whost::Listener {
    std::mutex mu;
    std::condition_variable cv;
    bool got_exit = false;
    whost::ExitInfo last_exit;

    void OnEvent(int32_t, std::string_view) override {}
    int32_t OnBridge(uint8_t, wproto::Reader &, wproto::Writer *) override { return wproto::kOk; }
    void OnExit(const whost::ExitInfo &info) override {
        std::lock_guard lock(mu);
        last_exit = info;
        got_exit = true;
        cv.notify_all();
    }
};

} // namespace

TEST(format_proc_status_extracts_key_fields) {
    const char *sample =
            "Name:\tlibmaacore_work\n"
            "Umask:\t0077\n"
            "State:\tD (disk sleep)\n"
            "Tgid:\t14580\n"
            "Pid:\t14580\n"
            "PPid:\t14524\n"
            "TracerPid:\t0\n"
            "Threads:\t2\n"
            "SigPnd:\t0000000000000100\n"
            "ShdPnd:\t0000000000000100\n"
            "SigBlk:\t0000000000000000\n";
    const std::string out = whost::FormatProcStatus(sample);
    CHECK(out.find("state=D (disk sleep)") != std::string::npos);
    CHECK(out.find("ppid=14524") != std::string::npos);
    CHECK(out.find("tracer=0") != std::string::npos);
    CHECK(out.find("threads=2") != std::string::npos);
    CHECK(out.find("sigpnd=0000000000000100") != std::string::npos);
    CHECK(out.find("shdpnd=0000000000000100") != std::string::npos);
    CHECK(out.find("sigblk=0000000000000000") != std::string::npos);
    CHECK(out.find("Umask") == std::string::npos);
}

TEST(format_proc_status_handles_tracing_stop_and_partial_input) {
    const char *sample =
            "State:\tt (tracing stop)\n"
            "TracerPid:\t9999\n";
    const std::string out = whost::FormatProcStatus(sample);
    CHECK(out == "state=t (tracing stop) tracer=9999");
}

TEST(read_proc_diag_self_and_missing) {
    const std::string self = whost::ReadProcDiag(getpid());
    CHECK(self.find("state=") != std::string::npos);
    CHECK(self.find("ppid=") != std::string::npos);
    CHECK(self.find("tracer=") != std::string::npos);
    CHECK(self.find("threads=") != std::string::npos);
    CHECK(whost::ReadProcDiag(-1).empty());
    const std::string missing = whost::ReadProcDiag(2147483000);
    CHECK(missing.find("proc_errno=") != std::string::npos);
}

TEST(boot_stage_names_complete) {
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageNone), "none") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageMain), "main") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageDlopenWorker), "dlopen_worker") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageWorkerEntry), "worker_entry") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageShadowHook), "shadowhook") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageByteHook), "bytehook") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageCrashInit), "crash_init") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageDlopenCore), "dlopen_core") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageCtrlLoop), "ctrl_loop") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageStatusAttached), "status_attached") == 0);
    CHECK(std::strcmp(wproto::BootStageName(wproto::kStageHello), "hello") == 0);
    CHECK(std::strcmp(wproto::BootStageName(999), "unknown") == 0);
}

TEST(start_timeout_reports_step_pid_stage_and_stderr) {
    const std::string dir = "/data/local/tmp/maameow_native_tests/host_test_hang";
    mkdir("/data/local/tmp/maameow_native_tests", 0700);
    mkdir(dir.c_str(), 0700);
    const std::string fake_exe = dir + "/libmaacore_worker.so";
    unlink(fake_exe.c_str());
    const int fd = open(fake_exe.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0755);
    CHECK(fd >= 0);
    const char *script = "#!/system/bin/sh\necho \"fake boot stderr\" >&2\nsleep 30\n";
    if (fd >= 0) {
        CHECK(write(fd, script, std::strlen(script)) > 0);
        close(fd);
    }

    whost::WorkerHost host;
    DummyListener l;
    whost::HostOptions opts;
    opts.ready_timeout_ms = 300;
    opts.crash_hang_ms = 500;
    std::string err;
    whost::ExitInfo fail;
    CHECK(!host.Start(dir, &l, opts, &err, &fail));
    CHECK(err.find("status=-7") != std::string::npos);
    CHECK(err.find("step=attach_status") != std::string::npos);
    CHECK(err.find("pid=") != std::string::npos);
    CHECK(err.find("stage=none") != std::string::npos);
    CHECK(err.find("signal 9") != std::string::npos);
    CHECK(err.find("fake boot stderr") != std::string::npos);
    CHECK(fail.pid > 0 && fail.signaled && fail.value == SIGKILL && fail.reason == whost::ExitReason::kKilled);
    CHECK(!host.Alive());

    unlink(fake_exe.c_str());
    rmdir(dir.c_str());
}

TEST_MAIN()
