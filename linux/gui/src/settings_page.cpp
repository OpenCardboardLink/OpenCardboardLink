#include "settings_page.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QFormLayout>
#include <QGroupBox>
#include <QHBoxLayout>
#include <QPushButton>
#include <QSaveFile>
#include <QVBoxLayout>
#include <algorithm>
#include <cmath>

namespace ocl::gui {

using server::CodecChoice;
using server::Config;

namespace {

QDoubleSpinBox* number(double low, double high, double step, int decimals, const QString& unit) {
    auto* box = new QDoubleSpinBox;
    box->setRange(low, high);
    box->setSingleStep(step);
    box->setDecimals(decimals);
    box->setSuffix(unit);
    return box;
}

QComboBox* choice(std::initializer_list<std::pair<const char*, const char*>> items) {
    auto* box = new QComboBox;
    for (const auto& [text, value] : items) box->addItem(text, value);
    return box;
}

void select(QComboBox* box, const char* value) { box->setCurrentIndex(std::max(box->findData(value), 0)); }

/** As it stands in the file, or nothing if it is the default. */
std::string text_of(const QDoubleSpinBox* box, float usual) {
    if (std::fabs(box->value() - double(usual)) < std::pow(10, -box->decimals()) / 2) return {};
    return QString::number(box->value(), 'f', box->decimals()).toStdString();
}

std::string text_of(const QCheckBox* box, bool usual) {
    return box->isChecked() == usual ? "" : box->isChecked() ? "yes" : "no";
}

std::string text_of(const QComboBox* box) {
    const std::string value = box->currentData().toString().toStdString();
    return value == "auto" ? "" : value;
}

}  // namespace

SettingsPage::SettingsPage(std::string path, std::function<void()> saved) : path_(std::move(path)) {
    auto* page = new QVBoxLayout(this);

    auto* picture = new QGroupBox("Picture");
    auto* form = new QFormLayout(picture);
    automatic_rate_ = new QCheckBox("Automatic");
    rate_ = number(1, 200, 5, 1, " Mbit/s");
    auto* rate_row = new QHBoxLayout;
    rate_row->addWidget(automatic_rate_);
    rate_row->addWidget(rate_, 1);
    connect(automatic_rate_, &QCheckBox::toggled, rate_, &QWidget::setDisabled);
    codec_ = choice({{"Automatic", "auto"}, {"H.264", "h264"}, {"H.265", "h265"}});
    encoder_ = choice({{"Automatic", "auto"},
                       {"NVIDIA (NVENC)", "nvenc"},
#ifdef _WIN32
                       {"AMD (AMF)", "amf"},
                       {"Intel (Quick Sync)", "qsv"},
#else
                       {"AMD or Intel (VAAPI)", "vaapi"},
#endif
                       {"Processor, slow", "software"}});
    form->addRow("Highest bitrate", rate_row);
    form->addRow("Video format", codec_);
    form->addRow("Encode with", encoder_);
    page->addWidget(picture);

    auto* connection = new QGroupBox("Connection and body");
    form = new QFormLayout(connection);
    wifi_ = new QCheckBox("Let paired phones in over Wi-Fi");
    eye_height_ = number(0, 3, 0.05, 2, " m");
    form->addRow(wifi_);
    form->addRow("Height of your eyes", eye_height_);
    page->addWidget(connection);

    auto* hands = new QGroupBox("Joy-Cons");
    form = new QFormLayout(hands);
    joycons_ = new QCheckBox("Use Joy-Cons connected to this PC");
    arm_model_ = new QCheckBox("Move the hands as arms would when they turn");
    hand_speed_ = number(0, 5, 0.1, 2, " m/s");
    body_speed_ = number(0, 5, 0.1, 2, " m/s");
    deadzone_ = number(0, 0.9, 0.01, 2, "");
    pitch_ = number(-90, 90, 5, 0, "°");
    form->addRow(joycons_);
    form->addRow(arm_model_);
    form->addRow("Speed of a hand", hand_speed_);
    form->addRow("Speed of the body", body_speed_);
    form->addRow("Stick deadzone", deadzone_);
    form->addRow("Tilt of the pointer", pitch_);
    for (QWidget* w : std::initializer_list<QWidget*>{arm_model_, hand_speed_, body_speed_, deadzone_, pitch_})
        connect(joycons_, &QCheckBox::toggled, w, &QWidget::setEnabled);
    page->addWidget(hands);

    auto* row = new QHBoxLayout;
    message_ = new QLabel;
    message_->setWordWrap(true);
    auto* button = new QPushButton("Save");
    button->setObjectName("save");
    row->addWidget(message_, 1);
    row->addWidget(button);
    page->addLayout(row);
    page->addStretch();
    connect(button, &QPushButton::clicked, this, [this, saved = std::move(saved)] {
        const QString problem = save();
        message_->setText(problem.isEmpty() ? "Saved" : problem);
        if (problem.isEmpty()) saved();
    });
    load();
}

void SettingsPage::load() {
    Config c;
    const auto errors = server::load_config(path_, true, c);
    automatic_rate_->setChecked(c.bitrate_kbps == 0);
    rate_->setDisabled(c.bitrate_kbps == 0);
    rate_->setValue(c.bitrate_kbps == 0 ? 40 : c.bitrate_kbps / 1000.0);
    select(codec_, c.codec == CodecChoice::H264 ? "h264" : c.codec == CodecChoice::H265 ? "h265" : "auto");
    select(encoder_, c.encoder == VideoBackend::Nvenc      ? "nvenc"
                     : c.encoder == VideoBackend::Vaapi    ? "vaapi"
                     : c.encoder == VideoBackend::Amf      ? "amf"
                     : c.encoder == VideoBackend::Qsv      ? "qsv"
                     : c.encoder == VideoBackend::Software ? "software"
                                                           : "auto");
    wifi_->setChecked(c.wifi);
    eye_height_->setValue(double(c.eye_height_m));
    joycons_->setChecked(c.joycons);
    arm_model_->setChecked(c.joycon.arm_model);
    hand_speed_->setValue(double(c.joycon.hand_speed));
    body_speed_->setValue(double(c.joycon.body_speed));
    deadzone_->setValue(double(c.joycon.stick_deadzone));
    pitch_->setValue(double(c.joycon.pointing_pitch_deg));
    for (QWidget* w : std::initializer_list<QWidget*>{arm_model_, hand_speed_, body_speed_, deadzone_, pitch_})
        w->setEnabled(c.joycons);
    message_->setText(errors.empty() ? QString() : QString::fromStdString(errors[0]));
}

std::vector<std::pair<std::string, std::string>> SettingsPage::values() const {
    const Config usual;
    return {{"bitrate_mbps", automatic_rate_->isChecked() ? "" : QString::number(rate_->value(), 'f', 1).toStdString()},
            {"codec", text_of(codec_)},
            {"encoder", text_of(encoder_)},
            {"wifi", text_of(wifi_, usual.wifi)},
            {"eye_height_m", text_of(eye_height_, usual.eye_height_m)},
            {"joycons", text_of(joycons_, usual.joycons)},
            {"joycon_arm_model", text_of(arm_model_, usual.joycon.arm_model)},
            {"joycon_hand_speed", text_of(hand_speed_, usual.joycon.hand_speed)},
            {"joycon_body_speed", text_of(body_speed_, usual.joycon.body_speed)},
            {"joycon_stick_deadzone", text_of(deadzone_, usual.joycon.stick_deadzone)},
            {"joycon_pointing_pitch_deg", text_of(pitch_, usual.joycon.pointing_pitch_deg)}};
}

QString SettingsPage::save() {
    if (path_.empty()) return "There is no home directory to keep settings in";
    const QString path = QString::fromStdString(path_);
    std::string text;
    if (QFile old(path); old.exists()) {
        if (!old.open(QIODevice::ReadOnly)) return "Cannot read " + path + ": " + old.errorString();
        text = old.readAll().toStdString();
    }
    for (const auto& [key, value] : values()) text = server::change_config(text, key, value);
    QDir().mkpath(QFileInfo(path).path());
    QSaveFile file(path);  // so that a full disk does not cost the old settings
    if (!file.open(QIODevice::WriteOnly) || file.write(text.data(), qint64(text.size())) != qint64(text.size()) ||
        !file.commit())
        return "Cannot save " + path + ": " + file.errorString();
    return {};
}

}  // namespace ocl::gui
