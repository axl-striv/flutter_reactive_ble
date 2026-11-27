import CoreBluetooth

struct CharacteristicNotifyTaskController: PeripheralTaskController {

    typealias TaskSpec = CharacteristicNotifyTaskSpec

    private let task: SubjectTask

    init(_ task: SubjectTask) {
        self.task = task
    }

    /// Starts this task unless one is already applying its state: a second
    /// `setNotifyValue` would repeat that state, and its callback would then
    /// complete a queued task that never reached the radio.
    func start(isNotifying: Bool, requiresReset: Bool, apply: (Bool) -> Bool) -> SubjectTask {
        guard case .pending = task.state
        else { return task }

        // A failed disable can leave CoreBluetooth's cached flag on. Retry
        // the disable once and wait for its acknowledgement before enabling.
        if requiresReset && isNotifying && task.params.state.isOn {
            guard apply(false)
            else { return task.with(state: task.state.finished(CharacteristicNotifyError.unExpected)) }
            return task.with(state: task.state.processing(.resetting))
        }

        // Already in this state: no callback to wait for.
        guard isNotifying != task.params.state.isOn
        else { return task.with(state: task.state.finished(nil)) }

        guard apply(task.params.state.isOn)
        else { return task.with(state: task.state.finished(CharacteristicNotifyError.unExpected)) }

        return task.with(state: task.state.processing(.applying))
    }

    func cancel(error: Error) -> SubjectTask {
        return task.with(state: task.state.finished(error))
    }

    func complete(error: Error?, isNotifying: Bool, apply: (Bool) -> Bool) -> SubjectTask {
        guard case .processing(_, let stage) = task.state
        else { return task }

        if case .resetting = stage, error == nil {
            guard !isNotifying, apply(true)
            else { return task.with(state: task.state.finished(CharacteristicNotifyError.resetNotConfirmed)) }
            return task.with(state: task.state.processing(.applying))
        }
        return task.with(state: task.state.finished(error))
    }

    private enum CharacteristicNotifyError: Error {
            case unExpected
            case resetNotConfirmed
            }
}
