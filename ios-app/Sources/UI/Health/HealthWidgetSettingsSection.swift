import SwiftUI

struct HealthWidgetSettingsSection: View {
    @AppStorage(HealthWidgetPublisher.enabledKey) private var enabled = false
    @AppStorage(HealthWidgetPublisher.goalKey) private var goal = 8_000

    var body: some View {
        Section {
            Toggle(LoxisL10n.tr("health.widget.setting"), isOn: Binding(get: { enabled }, set: { value in
                HealthWidgetPublisher.shared.setEnabled(value)
                enabled = value
            }))
            if enabled {
                Stepper(value: Binding(get: { goal }, set: { value in
                    HealthWidgetPublisher.shared.setGoal(value)
                    goal = value
                }), in: 500...100_000, step: 500) {
                    HStack { Text(LoxisL10n.tr("health.widget.goal")); Spacer(); Text(goal, format: .number) }
                }
            }
        } footer: { Text(LoxisL10n.tr("health.widget.privacy")) }
    }
}
