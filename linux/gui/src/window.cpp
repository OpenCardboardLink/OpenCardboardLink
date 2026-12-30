#include "window.h"

#include <QDesktopServices>
#include <QFontDatabase>
#include <QGridLayout>
#include <QHBoxLayout>
#include <QPainter>
#include <QScrollArea>
#include <QTimer>
#include <QUrl>
#include <QVBoxLayout>

#include "config.h"

namespace ocl::gui {
namespace {

/** For small screens and large fonts. */
QScrollArea* scrolling(QWidget* page) {
    auto* area = new QScrollArea;
    area->setWidget(page);
    area->setWidgetResizable(true);
    area->setFrameShape(QFrame::NoFrame);
    return area;
}

}  // namespace

Dot::Dot(State state) : state_(state) { setFixedSize(14, 14); }

void Dot::set(State state) {
    if (state == state_) return;
    state_ = state;
    update();
}

void Dot::paintEvent(QPaintEvent*) {
    static constexpr QRgb kColors[] = {0xff9a9996, 0xffe5a50a, 0xff2ec27e, 0xffe01b24};
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing);
    p.setPen(Qt::NoPen);
    p.setBrush(QColor(kColors[state_]));
    p.drawEllipse(rect().adjusted(1, 1, -1, -1));
}

Window::Window(const server::Options& options) : options_(options) {
    setWindowTitle("OpenCardboardLink " OCL_VERSION);
    resize(660, 580);

    tabs_ = new QTabWidget;
    tabs_->addTab(make_status_page(), "Status");
    tabs_->addTab(scrolling(new SettingsPage(server::config_path(),
                                             [this] {
                                                 if (client_.running()) start();  // again, with the new settings
                                             })),
                  "Settings");
    setup_ = new SetupPage([this] { return client_.running(); });
    const int setup_tab = tabs_->addTab(scrolling(setup_), "Setup");
    log_ = new QPlainTextEdit;
    log_->setReadOnly(true);
    log_->setMaximumBlockCount(5000);
    log_->setFont(QFontDatabase::systemFont(QFontDatabase::FixedFont));
    tabs_->addTab(log_, "Log");
    setCentralWidget(tabs_);
    connect(tabs_, &QTabWidget::currentChanged, this, [this, setup_tab](int tab) {
        if (setup_checked_ || tab != setup_tab) return;
        setup_checked_ = true;
        setup_->check();
    });

    auto* timer = new QTimer(this);
    connect(timer, &QTimer::timeout, this, [this] { refresh(); });
    timer->start(200);
    refresh();
}

QWidget* Window::make_status_page() {
    auto* page = new QWidget;
    auto* column = new QVBoxLayout(page);
    auto* grid = new QGridLayout;
    grid->setColumnStretch(2, 1);
    grid->setVerticalSpacing(12);
    int row = 0;
    const auto add = [&](const char* name) {
        const Line line{new Dot, new QLabel};
        line.text->setWordWrap(true);
        line.text->setTextInteractionFlags(Qt::TextSelectableByMouse);
        line.text->setObjectName(QString(name).toLower());
        auto* title = new QLabel(name);
        QFont bold = title->font();
        bold.setBold(true);
        title->setFont(bold);
        grid->addWidget(line.dot, row, 0, Qt::AlignTop);
        grid->addWidget(title, row, 1, Qt::AlignTop);
        grid->addWidget(line.text, row++, 2);
        return line;
    };
    phone_ = add("Phone");
    steamvr_ = add("SteamVR");
    video_ = add("Video");
    joycons_ = add("Joy-Cons");
    column->addLayout(grid);
    measured_ = new QLabel;
    measured_->setObjectName("measured");
    measured_->setToolTip("The delay is from SteamVR's picture until the phone showed it.");
    column->addWidget(measured_);
    column->addStretch();
    hint_ = new QLabel;
    hint_->setObjectName("hint");
    hint_->setWordWrap(true);
    column->addWidget(hint_);

    pattern_ = new QCheckBox("Send a test picture instead of SteamVR's");
    pattern_->setChecked(options_.test_pattern);
    column->addWidget(pattern_);
    connect(pattern_, &QCheckBox::toggled, this, [this](bool on) {
        options_.test_pattern = on;
        if (client_.running()) start();
    });
    auto* buttons = new QHBoxLayout;
    start_stop_ = new QPushButton;
    start_stop_->setObjectName("start_stop");
    open_steamvr_ = new QPushButton("Open SteamVR");
    buttons->addWidget(start_stop_);
    buttons->addWidget(open_steamvr_);
    buttons->addStretch();
    column->addLayout(buttons);
    connect(start_stop_, &QPushButton::clicked, this, [this] {
        if (client_.running()) stop();
        else start();
    });
    connect(open_steamvr_, &QPushButton::clicked, this,
            [] { QDesktopServices::openUrl(QUrl("steam://rungameid/250820")); });
    return page;
}

void Window::start() {
    server::Options options = options_;
    const auto errors = server::load_config(server::config_path(), true, options.config);
    client_.stop();
    problem_ = QString::fromStdString(errors.empty() ? client_.start(options) : errors[0]);
    refresh();
}

void Window::stop() {
    client_.stop();
    problem_.clear();
    refresh();
}

void Window::show_line(const Line& line, Dot::State state, const QString& text) {
    line.dot->set(state);
    if (line.text->text() != text) line.text->setText(text);
}

void Window::refresh() {
    for (const QString& line : take_log()) log_->appendPlainText(line);
    const auto status = client_.status();
    start_stop_->setText(status ? "Stop" : "Start");
    if (!status) {
        for (const Line& line : {phone_, steamvr_, video_, joycons_}) show_line(line, Dot::Off, "–");
        measured_->clear();
        hint_->setText(problem_.isEmpty() ? "Stopped. Phones cannot connect now." : problem_);
        return;
    }
    const auto text = [](const std::string& s) { return s.empty() ? QString("…") : QString::fromStdString(s); };
    show_line(phone_, status->phone_connected ? Dot::Good : Dot::Waiting, text(status->phone));
    if (options_.test_pattern) show_line(steamvr_, Dot::Off, "not used");
    else show_line(steamvr_, status->steamvr_connected ? Dot::Good : Dot::Waiting, text(status->steamvr));
    show_line(video_, status->video_problem ? Dot::Bad : status->video_flows ? Dot::Good : Dot::Off, text(status->video));
    show_line(joycons_, status->joycons.find(": connected") != std::string::npos ? Dot::Good : Dot::Off,
              status->joycons.empty() ? QString("not used") : text(status->joycons));
    QString measured;
    if (status->video_flows) {
        measured = QString("%1 pictures a second, %2 Mbit/s").arg(status->fps, 0, 'f', 0).arg(status->mbit_per_second, 0, 'f', 1);
        if (status->delay_ms > 0) measured += QString(", %1 ms delay").arg(status->delay_ms, 0, 'f', 0);
    }
    measured_->setText(measured);
    hint_->setText(!status->phone_connected ? "Connect the phone, then open PC VR in the app."
                   : !status->steamvr_connected && !options_.test_pattern
                       ? "Now start SteamVR. It looks for headsets only when it starts, so restart it if it is open."
                       : "");
}

}  // namespace ocl::gui
