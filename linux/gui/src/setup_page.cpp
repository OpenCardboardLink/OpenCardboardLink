#include "setup_page.h"

#include <QFile>
#include <QFileDialog>
#include <QHBoxLayout>
#include <QMessageBox>
#include <QProcess>
#include <QStandardPaths>
#include <QTimer>
#include <memory>

#include "ocl/wifi.h"
#include "pc.h"
#include "steamvr.h"
#include "window.h"

namespace ocl::gui {

using server::Check;

SetupPage::SetupPage(std::function<bool()> client_runs) : client_runs_(std::move(client_runs)) {
    auto* page = new QVBoxLayout(this);
    auto* top = new QHBoxLayout;
    message_ = new QLabel("See what this PC still needs.");
    message_->setWordWrap(true);
    message_->setTextInteractionFlags(Qt::TextSelectableByMouse);
    check_ = new QPushButton("Check this PC");
    top->addWidget(message_, 1);
    top->addWidget(check_);
    page->addLayout(top);
    list_ = new QVBoxLayout;
    page->addLayout(list_);
    page->addStretch();

    auto* row = new QHBoxLayout;
    auto* remove = new QPushButton("Remove the SteamVR driver");
    auto* forget = new QPushButton("Forget paired phones");
    auto* report = new QPushButton("Save a report…");
    report->setToolTip("Collects what helps to find a problem in one text file. It sends nothing.");
    for (QPushButton* b : {remove, forget, report}) row->addWidget(b);
    row->addStretch();
    page->addLayout(row);

    connect(check_, &QPushButton::clicked, this, [this] { check(); });
    connect(remove, &QPushButton::clicked, this, [this] { change_driver(false); });
    connect(report, &QPushButton::clicked, this, [this] { make_report(); });
    connect(forget, &QPushButton::clicked, this, [this] {
        if (QMessageBox::question(this, "Forget paired phones",
                                  "No phone can connect over Wi-Fi until it is paired again by cable. Forget them?") !=
            QMessageBox::Yes)
            return;
        say(forget_phones(server::wifi_directory()) ? "All phones are forgotten." : "Cannot delete the list of phones.");
    });
}

SetupPage::~SetupPage() {
    if (thread_) thread_->wait();
}

void SetupPage::check() {
    if (thread_) return;
    check_->setEnabled(false);
    say("Looking…");
    server::Config config;
    server::load_config(server::config_path(), true, config);
    auto result = std::make_shared<std::vector<Check>>();
    thread_ = QThread::create([config, result, running = client_runs_()] { *result = server::check_pc(config, running); });
    thread_->setParent(this);
    connect(thread_, &QThread::finished, this, [this, result] {
        thread_->deleteLater();
        thread_ = nullptr;
        check_->setEnabled(true);
        show_checks(*result);
    });
    thread_->start();
}

void SetupPage::show_checks(const std::vector<Check>& checks) {
    while (QLayoutItem* item = list_->takeAt(0)) {
        delete item->widget();
        delete item;
    }
    int missing = 0;
    for (const Check& check : checks) {
        auto* line = new QWidget;
        auto* row = new QHBoxLayout(line);
        row->setContentsMargins(0, 2, 0, 2);
        const bool good = check.state == Check::State::Good, bad = check.state == Check::State::Missing;
        missing += bad;
        row->addWidget(new Dot(good ? Dot::Good : bad ? Dot::Bad : Dot::Off));
        auto* what = new QLabel(QString::fromStdString(check.what));
        what->setMinimumWidth(80);
        auto* text = new QLabel(QString::fromStdString(check.text));
        text->setWordWrap(true);
        text->setTextInteractionFlags(Qt::TextSelectableByMouse);
        row->addWidget(what);
        row->addWidget(text, 1);
        if (check.fix != Check::Fix::None) {
            auto* fix = new QPushButton("Install");
            row->addWidget(fix);
            connect(fix, &QPushButton::clicked, this, [this, kind = check.fix] {
                if (kind == Check::Fix::InstallDriver) change_driver(true);
                else install_rules();
            });
        }
        list_->addWidget(line);
    }
    say(missing == 0   ? QString("Everything needed is there.")
        : missing == 1 ? QString("One thing is missing.")
                       : QString("%1 things are missing.").arg(missing));
}

void SetupPage::change_driver(bool add) {
    const std::string directory = server::find_driver_directory();
    if (directory.empty()) return say("The SteamVR driver was not found next to this program.");
    const std::string problem = server::register_driver(directory, add);
    if (!problem.empty()) return say(QString::fromStdString(problem));
    // Later, because this may come from a button that show_checks() deletes.
    QTimer::singleShot(0, this, [this] { check(); });
    QMessageBox::information(this, "SteamVR driver",
                             QString(add ? "SteamVR now loads the driver." : "SteamVR no longer loads the driver.") +
                                 " Restart SteamVR if it is running.");
}

void SetupPage::install_rules() {
    const auto rules = server::find_rules();
    if (rules.empty()) return say("The udev rules were not found. See linux/README.md.");
    say("Waiting for your password…");
    // The paths are arguments of the script and never part of its text.
    run("pkexec",
        {"/bin/sh", "-c",
         "cp -- \"$1\" \"$2\" /etc/udev/rules.d/ && udevadm control --reload && udevadm trigger --subsystem-match=usb "
         "--subsystem-match=hidraw",
         "sh", QString::fromStdString(rules[0]), QString::fromStdString(rules[1])},
        [this](int code, const QByteArray& output) {
            if (code == -1) return say("pkexec is missing. Install the rules by hand, see linux/README.md.");
            if (code == 126 || code == 127) return say("Not installed.");
            if (code != 0) return say("Not installed: " + QString::fromLocal8Bit(output).trimmed());
            check();
        });
}

void SetupPage::make_report() {
    const auto command = server::report_command();
    if (command.empty()) return say("The script for the report was not found. It is in the folder of the source.");
    QStringList arguments;
    for (size_t i = 1; i < command.size(); ++i) arguments << QString::fromStdString(command[i]);
    const QString path = QFileDialog::getSaveFileName(
        this, "Save a report", QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation) + "/report.txt");
    if (path.isEmpty()) return;
    say("Collecting…");
    run(QString::fromStdString(command[0]), arguments, [this, path](int code, const QByteArray& output) {
        if (code != 0 || output.isEmpty()) return say("The report failed.");
        QFile file(path);
        if (!file.open(QIODevice::WriteOnly) || file.write(output) != output.size())
            return say("Cannot write " + path + ": " + file.errorString());
        say("Saved as " + path + ". Look at it before you send it.");
    });
}

void SetupPage::run(const QString& program, const QStringList& arguments, std::function<void(int, QByteArray)> done) {
    auto* process = new QProcess(this);
    process->setProcessChannelMode(QProcess::MergedChannels);
    connect(process, &QProcess::finished, this, [process, done](int code, QProcess::ExitStatus status) {
        process->deleteLater();
        done(status == QProcess::NormalExit ? code : 1, process->readAll());
    });
    connect(process, &QProcess::errorOccurred, this, [process, done](QProcess::ProcessError error) {
        if (error != QProcess::FailedToStart) return;  // finished() follows the others
        process->deleteLater();
        done(-1, {});
    });
    process->start(program, arguments);
}

}  // namespace ocl::gui
