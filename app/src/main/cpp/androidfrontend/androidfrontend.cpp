/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
#include <algorithm>
#include <functional>
#include <utility>

#include <fcitx/addonfactory.h>
#include <fcitx/addonmanager.h>
#include <fcitx/candidatelist.h>
#include <fcitx/focusgroup.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/inputpanel.h>
#include <fcitx/statusarea.h>
#include <fcitx-utils/event.h>
#include <fcitx-utils/stringutils.h>

#include "androidfrontend.h"

namespace fcitx {

class AndroidInputContext : public InputContextV2 {
public:
    AndroidInputContext(AndroidFrontend *frontend,
                        InputContextManager &inputContextManager,
                        int uid,
                        const std::string &pkgName)
            : InputContextV2(inputContextManager, pkgName),
              frontend_(frontend),
              uid_(uid) {
        created();
    }

    ~AndroidInputContext() override {
        frontend_->releaseInputContext(uid_);
        destroy();
    }

    [[nodiscard]] const char *frontend() const override { return "androidfrontend"; }

    void commitStringImpl(const std::string &text) override {
        frontend_->commitString(text, -1);
    }

    void commitStringWithCursorImpl(const std::string &text, size_t cursor) override {
        frontend_->commitString(text, static_cast<int>(cursor));
    }

    void forwardKeyImpl(const ForwardKeyEvent &key) override {
        frontend_->forwardKey(key.rawKey(), key.isRelease());
    }

    void deleteSurroundingTextImpl(int offset, unsigned int size) override {
        const int before = -offset;
        const int after = offset + static_cast<int>(size);
        if (before < 0 || after < 0) {
            FCITX_WARN() << "Invalid deleteSurrounding request: offset=" << offset << ", size="
                         << size;
            return;
        }
        frontend_->deleteSurrounding(before, after);
    }

    void updatePreeditImpl() override {
        auto preedit = filterText(inputPanel().clientPreedit());
        if (batching_) {
            pendingPreedit_ = std::move(preedit);
        } else {
            frontend_->updateClientPreedit(preedit);
        }
    }

    [[nodiscard]] bool isComposing() const {
        const InputPanel &ip = inputPanel();
        return !ip.clientPreedit().empty() || !ip.preedit().empty();
    }

    /**
     * Identifies text, cursor, and top candidate of current composition, empty if there isn't one
     */
    [[nodiscard]] std::string compositionSignature() const {
        if (!isComposing()) return {};
        const InputPanel &ip = inputPanel();
        std::string firstCandidate;
        if (const auto &list = ip.candidateList()) {
            if (const auto &bulk = list->toBulk()) {
                if (bulk->totalSize() != 0) {
                    try {
                        firstCandidate = bulk->candidateFromAll(0).text().toString();
                    } catch (const std::invalid_argument &) {
                    }
                }
            } else if (list->size() > 0) {
                firstCandidate = list->candidate(0).text().toString();
            }
        }
        const auto content = stringutils::concat(
                ip.clientPreedit().toString(), "\n", ip.clientPreedit().cursor(), "\n",
                ip.preedit().toString(), "\n", ip.preedit().cursor(), "\n",
                firstCandidate
        );
        // hash it, because some characters won't survive the round trip via JNI's modified UTF-8
        return std::to_string(std::hash<std::string>{}(content));
    }

    /**
     * Current composition up to its cursor. Doesn't change when a key was ignored, whereas
     * Rime may append a hint to the preedit in that case.
     */
    [[nodiscard]] std::string composedText() const {
        std::string result;
        const InputPanel &ip = inputPanel();
        for (const Text *text: {&ip.clientPreedit(), &ip.preedit()}) {
            const auto content = text->toString();
            const auto cursor = text->cursor();
            result += cursor < 0 ? content : content.substr(0, std::min<size_t>(cursor, content.size()));
            result += '\n';
        }
        return result;
    }

    /**
     * Hold UI updates back until [endBatch], then deliver only the latest state
     */
    void beginBatch() { batching_ = true; }

    void endBatch() {
        flushPreedit();
        batching_ = false;
        if (std::exchange(pendingInputPanel_, false)) flushInputPanel();
        if (std::exchange(pendingStatusArea_, false)) frontend_->updateStatusArea();
    }

    /**
     * Must be called before anything else that modifies text in the client
     */
    void flushPreedit() {
        if (!pendingPreedit_) return;
        frontend_->updateClientPreedit(*pendingPreedit_);
        pendingPreedit_.reset();
    }

    void flushUI(UserInterfaceComponent component) {
        switch (component) {
            case UserInterfaceComponent::InputPanel:
                if (batching_) pendingInputPanel_ = true;
                else flushInputPanel();
                break;
            case UserInterfaceComponent::StatusArea:
                if (batching_) pendingStatusArea_ = true;
                else frontend_->updateStatusArea();
                break;
        }
    }

    void updateInputPanel() {
        const InputPanel &ip = inputPanel();
        if (ip.empty()) {
          frontend_->updateInputPanel(/*preedit=*/{},
                                      /*auxUp=*/ip.overlayMessage(),
                                      /*auxDown=*/{},
                                      /*tabs=*/{});
          return;
        }
        std::vector<CandidateActionEntity> tabs;
        auto list = ip.candidateList();
        if (list) {
            auto tabbed = ip.candidateList()->toTabbed();
            if (tabbed) {
                auto tabActions = tabbed->tabActions();
                for (const auto &a: tabActions) {
                    tabs.emplace_back(a);
                }
            }
        }
        frontend_->updateInputPanel(
                filterText(ip.preedit()),
                filterText(ip.auxUp()),
                filterText(ip.auxDown()),
                tabs
        );
    }

    void updateCandidatesBulk() {
        std::vector<CandidateEntity> candidates;
        int total = 0;
        const auto &list = inputPanel().candidateList();
        if (list) {
            const auto &bulk = list->toBulk();
            if (bulk) {
                total = bulk->totalSize();
                // limit candidate count to 16 (for paging)
                const int limit = total < 0 ? 16 : std::min(total, 16);
                for (int i = 0; i < limit; i++) {
                    try {
                        // maybe unnecessary; I don't see anywhere using `CandidateWord::setPlaceHolder`
                        // if (candidate.isPlaceHolder()) continue;
                        candidates.emplace_back(candidateEntity(bulk->candidateFromAll(i)));
                    } catch (const std::invalid_argument &e) {
                        FCITX_WARN() << "updateCandidatesBulk(): " << e.what();
                        total = static_cast<int>(candidates.size());
                        break;
                    }
                }
            } else {
                total = list->size();
                for (int i = 0; i < total; i++) {
                    candidates.emplace_back(candidateEntity(list->candidate(i)));
                }
            }
        }
        frontend_->updateCandidateList(candidates, total);
    }

    void updateCandidatesPaged() {
        const auto &list = inputPanel().candidateList();
        if (!list) {
            frontend_->updatePagedCandidate(PagedCandidateEntity::Empty);
            return;
        }
        int cursorIndex = list->cursorIndex();
        CandidateLayoutHint layoutHint = list->layoutHint();
        bool hasPrev = false;
        bool hasNext = false;
        const auto &pageable = list->toPageable();
        if (pageable) {
            hasPrev = pageable->hasPrev();
            hasNext = pageable->hasNext();
        }
        int size = list->size();
        std::vector<CandidateEntity> candidates;
        candidates.reserve(size);
        for (int i = 0; i < size; i++) {
            candidates.emplace_back(candidateEntityWithLabel(list->label(i), list->candidate(i)));
        }
        PagedCandidateEntity paged(candidates, cursorIndex, layoutHint, hasPrev, hasNext);
        frontend_->updatePagedCandidate(paged);
    }

    bool selectCandidateBulk(int idx) {
        const auto &list = inputPanel().candidateList();
        if (!list) {
            return false;
        }
        const auto &bulk = list->toBulk();
        try {
            if (bulk) {
                bulk->candidateFromAll(idx).select(this);
            } else {
                list->candidate(idx).select(this);
            }
        } catch (const std::invalid_argument &e) {
            FCITX_WARN() << "selectCandidate index out of range";
            return false;
        }
        return true;
    }

    bool selectCandidatePaged(int idx) {
        const auto &list = inputPanel().candidateList();
        if (!list) {
            return false;
        }
        try {
            list->candidate(idx).select(this);
        } catch (const std::invalid_argument &e) {
            FCITX_WARN() << "selectCandidate index out of range";
            return false;
        }
        return true;
    }

    std::vector<CandidateEntity> getCandidates(const int offset, const int limit) {
        std::vector<CandidateEntity> candidates;
        const auto &list = inputPanel().candidateList();
        if (list) {
            const int last = offset + limit;
            const auto &bulk = list->toBulk();
            if (bulk) {
                const int totalSize = bulk->totalSize();
                const int end = totalSize < 0 ? last : std::min(totalSize, last);
                for (int i = offset; i < end; i++) {
                    try {
                        candidates.emplace_back(candidateEntity(bulk->candidateFromAll(i)));
                    } catch (const std::invalid_argument &e) {
                        break;
                    }
                }
            } else {
                const int end = std::min(list->size(), last);
                for (int i = offset; i < end; i++) {
                    candidates.emplace_back(candidateEntityWithLabel(list->label(i), list->candidate(i)));
                }
            }
        }
        return candidates;
    }

    std::vector<CandidateActionEntity> getCandidateAction(const int idx) {
        std::vector<CandidateActionEntity> actions;
        const auto &list = inputPanel().candidateList();
        if (list) {
            const auto &actionable = list->toActionable();
            if (actionable) {
                if (idx >= list->size()) {
                    const auto &bulk = list->toBulk();
                    if (bulk) {
                        try {
                            const auto &c = bulk->candidateFromAll(idx);
                            for (const auto &a: actionable->candidateActions(c)) {
                                actions.emplace_back(a);
                            }
                        } catch (const std::exception &e) {
                            FCITX_WARN() << "getCandidateAction(" << idx << ") failed:" << e.what();
                        }
                    }
                } else {
                    const auto &c = list->candidate(idx);
                    for (const auto &a: actionable->candidateActions(c)) {
                        actions.emplace_back(a);
                    }
                }
            }
        }
        return actions;
    }

    void triggerCandidateAction(const int idx, const int actionIdx) {
        const auto &list = inputPanel().candidateList();
        if (!list) return;
        const auto &actionable = list->toActionable();
        if (!actionable) return;
        if (idx >= list->size()) {
            const auto &bulk = list->toBulk();
            if (bulk) {
                try {
                    const auto &c = bulk->candidateFromAll(idx);
                    actionable->triggerAction(c, actionIdx);
                } catch (const std::exception &e) {
                    FCITX_WARN() << "triggerCandidateAction(" << idx << ") failed:" << e.what();
                }
            }
        } else {
            const auto &c = list->candidate(idx);
            actionable->triggerAction(c, actionIdx);
        }
    }

    void triggerTabAction(const int idx) {
        const auto &list = inputPanel().candidateList();
        if (!list) return;
        const auto &tabbed = list->toTabbed();
        if (!tabbed) return;
        try {
            tabbed->triggerTabAction(idx);
        } catch (const std::exception &e) {
            FCITX_WARN() << "triggerTabAction(" << idx << ") failed:" << e.what();
        }
    }

    void offsetCandidatePage(int delta) {
        if (delta == 0) {
            return;
        }
        const auto &list = inputPanel().candidateList();
        if (!list) {
            return;
        }
        const auto &pageable = list->toPageable();
        if (!pageable) {
            return;
        }
        if (delta > 0 && pageable->hasNext()) {
            pageable->next();
            updateUserInterface(UserInterfaceComponent::InputPanel);
        } else if (delta < 0 && pageable->hasPrev()) {
            pageable->prev();
            updateUserInterface(UserInterfaceComponent::InputPanel);
        }
    }

private:
    AndroidFrontend *frontend_;
    int uid_;
    bool batching_ = false;
    bool pendingInputPanel_ = false;
    bool pendingStatusArea_ = false;
    std::optional<Text> pendingPreedit_;

    void flushInputPanel() {
        updateInputPanel();
        if (frontend_->pagingMode() == 0) {
            updateCandidatesBulk();
        } else {
            updateCandidatesPaged();
        }
    }

    inline Text filterText(const Text &orig) {
        return frontend_->instance()->outputFilter(this, orig);
    }

    inline std::string filterString(const Text &orig) {
        return filterText(orig).toString();
    }

    CandidateEntity candidateEntity(const CandidateWord &candidate) {
        return CandidateEntity("", filterString(candidate.text()),
                               filterString(candidate.comment()), candidate.spaceBetweenComment());
    }

    CandidateEntity candidateEntityWithLabel(const Text &label, const CandidateWord &candidate) {
        return CandidateEntity(filterString(label), filterString(candidate.text()),
                               filterString(candidate.comment()), candidate.spaceBetweenComment());
    }
};

AndroidFrontend::AndroidFrontend(Instance *instance)
        : instance_(instance),
          focusGroup_("android", instance->inputContextManager()),
          activeIC_(nullptr),
          icCache_(),
          eventHandlers_(),
          pagingMode_(0) {
    eventHandlers_.emplace_back(instance_->watchEvent(
            EventType::InputContextInputMethodActivated,
            EventWatcherPhase::Default,
            [this](Event &event) {
                auto &e = static_cast<InputMethodActivatedEvent &>(event);
                if (e.inputContext() != activeIC_) return;
                imChangeCallback(makeInputMethodStatus(activeIC_));
            }
    ));
    eventHandlers_.emplace_back(instance_->watchEvent(
            EventType::InputContextSwitchInputMethod,
            EventWatcherPhase::Default,
            [this](Event &event) {
                auto &e = static_cast<InputContextSwitchInputMethodEvent &>(event);
                if (e.inputContext() != activeIC_) return;
                const auto &reason = static_cast<std::underlying_type<InputMethodSwitchedReason>::type>(e.reason());
                const std::string &oldIM = e.oldInputMethod();
                switchInputMethodCallback(reason, oldIM);
            }
    ));
    eventHandlers_.emplace_back(instance_->watchEvent(
            EventType::InputContextFlushUI,
            EventWatcherPhase::Default,
            [this](Event &event) {
                auto &e = static_cast<InputContextFlushUIEvent &>(event);
                if (e.inputContext() != activeIC_) return;
                activeIC_->flushUI(e.component());
            }
    ));
}

void AndroidFrontend::keyEvent(const Key &key, bool isRelease, const int timestamp) {
    if (!activeIC_) return;
    KeyEvent keyEvent(activeIC_, key, isRelease);
    activeIC_->keyEvent(keyEvent);
    if (!keyEvent.accepted()) {
        auto sym = key.sym();
        keyEventCallback(sym, key.states(), Key::keySymToUnicode(sym), isRelease, timestamp);
    }
}

std::optional<std::string> AndroidFrontend::replaceComposition(
        const std::optional<std::string> &expected, int erase, const std::vector<Key> &keys) {
    auto *ic = activeIC_;
    if (!ic || !ic->hasFocus()) return std::nullopt;
    if (expected && *expected != ic->compositionSignature()) return std::nullopt;
    // Keys that input method doesn't want aren't passed on to the client: it may be still loading,
    // and nobody wants letters of a composition there, or its committed text to be deleted.
    const auto type = [ic](const Key &key) {
        KeyEvent event(ic, key, false);
        ic->keyEvent(event);
        return event.accepted();
    };
    const auto eraseUpTo = [&](size_t count) {
        const Key backspace(FcitxKey_BackSpace, KeyState::Virtual);
        while (count > 0 && ic->isComposing()) {
            if (!type(backspace)) return false;
            count--;
        }
        return true;
    };
    ic->beginBatch();
    bool complete = eraseUpTo(static_cast<size_t>(std::max(erase, 0)));
    if (complete && !keys.empty()) {
        auto composed = ic->composedText();
        auto sig = ic->compositionSignature();
        int unchangedLower = 0;
        size_t totalIgnoredKeys = 0;
        bool prevWasSingleAux = false;
        bool pendingSilentAuxMerge = false;
        for (size_t i = 0; i < keys.size(); i++) {
            const bool accepted = type(keys[i]);
            if (!accepted) {
                // it's not ready: take back only those keys that actually entered the composition
                complete = false;
                eraseUpTo(i - totalIgnoredKeys);
                break;
            }
            auto next = ic->composedText();
            auto nextSig = ic->compositionSignature();
            // Uppercase aux filter keys may be accepted by Rime without changing the visible
            // preedit text (e.g. when a Lua preedit filter strips aux letters). Under
            // tone_display / full_pinyin, a single lowercase key after a 1-letter aux
            // (e.g. `niR` + `x` -> `niRx`) can also merge silently until the next key splits
            // the syllable (`niRxl` -> `niR` + `xl`).
            const bool isAuxKey = keys[i].sym() >= FcitxKey_A && keys[i].sym() <= FcitxKey_Z;
            if (!isAuxKey && ic->isComposing()) {
                if (next == composed) {
                    unchangedLower++;
                    if (nextSig == sig) {
                        if (prevWasSingleAux && i + 1 < keys.size()) {
                            pendingSilentAuxMerge = true;
                        } else {
                            if (pendingSilentAuxMerge) {
                                totalIgnoredKeys++;
                                pendingSilentAuxMerge = false;
                            }
                            totalIgnoredKeys++;
                        }
                    } else {
                        pendingSilentAuxMerge = false;
                    }
                    if (unchangedLower >= 2 || (i + 1 == keys.size() && nextSig == sig)) {
                        // composition is too long: take back only those keys that arrived
                        if (pendingSilentAuxMerge) {
                            totalIgnoredKeys++;
                            pendingSilentAuxMerge = false;
                        }
                        complete = false;
                        eraseUpTo((i + 1) - totalIgnoredKeys);
                        break;
                    }
                } else {
                    unchangedLower = 0;
                    pendingSilentAuxMerge = false;
                }
                prevWasSingleAux = false;
            } else if (isAuxKey && ic->isComposing() && unchangedLower >= 1 &&
                       next == composed && nextSig == sig) {
                // a preceding lowercase key produced no change and this aux key also had no effect
                if (pendingSilentAuxMerge) {
                    totalIgnoredKeys++;
                    pendingSilentAuxMerge = false;
                }
                totalIgnoredKeys++;
                complete = false;
                eraseUpTo((i + 1) - totalIgnoredKeys);
                break;
            } else {
                unchangedLower = 0;
                pendingSilentAuxMerge = false;
                prevWasSingleAux = isAuxKey &&
                        (i > 0 && !(keys[i - 1].sym() >= FcitxKey_A && keys[i - 1].sym() <= FcitxKey_Z));
            }
            composed = std::move(next);
            sig = std::move(nextSig);
        }
    }
    ic->endBatch();
    if (!complete) return std::nullopt;
    return ic->compositionSignature();
}

void AndroidFrontend::updateStatusArea() {
    statusAreaUpdateCallback(makeStatusAreaActions(activeIC_), makeInputMethodStatus(activeIC_));
}

void AndroidFrontend::forwardKey(const Key &key, bool isRelease) {
    if (activeIC_) activeIC_->flushPreedit();
    auto sym = key.sym();
    keyEventCallback(sym, key.states(), Key::keySymToUnicode(sym), isRelease, -1);
}

void AndroidFrontend::commitString(const std::string &str, const int cursor) {
    if (activeIC_) activeIC_->flushPreedit();
    commitStringCallback(str, cursor);
}

void AndroidFrontend::updateCandidateList(const std::vector<CandidateEntity> &candidates, const int size) {
    candidateListCallback(candidates, size);
}

void AndroidFrontend::updateClientPreedit(const Text &clientPreedit) {
    preeditCallback(clientPreedit);
}

void AndroidFrontend::updateInputPanel(const Text &preedit, const Text &auxUp, const Text &auxDown, const std::vector<CandidateActionEntity> &tabs) {
    inputPanelCallback(preedit, auxUp, auxDown, tabs);
}

void AndroidFrontend::releaseInputContext(const int uid) {
    icCache_.release(uid);
}

bool AndroidFrontend::selectCandidate(int idx) {
    if (!activeIC_) return false;
    if (pagingMode_) {
        return activeIC_->selectCandidatePaged(idx);
    } else {
        return activeIC_->selectCandidateBulk(idx);
    }
}

std::vector<CandidateActionEntity> AndroidFrontend::getCandidateActions(const int idx) {
    if (!activeIC_) return {};
    return activeIC_->getCandidateAction(idx);
}

void AndroidFrontend::triggerCandidateAction(const int idx, const int actionIdx) {
    if (!activeIC_) return;
    activeIC_->triggerCandidateAction(idx, actionIdx);
}

void AndroidFrontend::triggerTabAction(const int idx) {
    if (!activeIC_) return;
    activeIC_->triggerTabAction(idx);
}

bool AndroidFrontend::isInputPanelEmpty() {
    if (!activeIC_) return true;
    return activeIC_->inputPanel().empty();
}

void AndroidFrontend::resetInputContext() {
    if (!activeIC_) return;
    activeIC_->reset();
}

void AndroidFrontend::repositionCursor(int position) {
    if (!activeIC_) return;
    InvokeActionEvent event(InvokeActionEvent::Action::LeftClick, position, activeIC_);
    activeIC_->invokeAction(event);
}

void AndroidFrontend::focusInputContext(bool focus) {
    if (!activeIC_) return;
    if (focus) {
        activeIC_->focusIn();
    } else {
        activeIC_->focusOut();
    }
}

void AndroidFrontend::activateInputContext(const int uid, const std::string &pkgName) {
    auto *ptr = icCache_.find(uid);
    if (ptr) {
        activeIC_ = dynamic_cast<AndroidInputContext *>(ptr->get());
    } else {
        auto *ic = new AndroidInputContext(this, instance_->inputContextManager(), uid, pkgName);
        activeIC_ = ic;
        icCache_.insert(uid, ic);
        ic->setFocusGroup(&focusGroup_);
    }
}

InputContext *AndroidFrontend::activeInputContext() const {
    return activeIC_;
}

void AndroidFrontend::deactivateInputContext(const int uid) {
    auto *ptr = icCache_.find(uid);
    if (!ptr) return;
    focusGroup_.setFocusedInputContext(nullptr);
    activeIC_ = nullptr;
}

void AndroidFrontend::setCapabilityFlags(uint64_t flag) {
    if (!activeIC_) return;
    activeIC_->setCapabilityFlags(CapabilityFlags(flag));
}

void AndroidFrontend::setCandidateListCallback(const CandidateListCallback &callback) {
    candidateListCallback = callback;
}

std::vector<CandidateEntity> AndroidFrontend::getCandidates(const int offset, const int limit) {
    if (!activeIC_) return {};
    return activeIC_->getCandidates(offset, limit);
}

void AndroidFrontend::deleteSurrounding(const int before, const int after) {
    if (activeIC_) activeIC_->flushPreedit();
    deleteSurroundingCallback(before, after);
}

void AndroidFrontend::showToast(const std::string &s) {
    toastCallback(s);
}

void AndroidFrontend::setCandidatePagingMode(const int mode) {
    pagingMode_ = mode;
    if (mode == 0) {
        activeIC_->updateCandidatesBulk();
    } else {
        activeIC_->updateCandidatesPaged();
    }
}

void AndroidFrontend::updatePagedCandidate(const PagedCandidateEntity &paged) {
    pagedCandidateCallback(paged);
}

void AndroidFrontend::offsetCandidatePage(int delta) {
    if (!activeIC_) return;
    activeIC_->offsetCandidatePage(delta);
}

void AndroidFrontend::triggerCandidateListTabAction(int id) {
    if (!activeIC_) return;
    activeIC_->triggerTabAction(id);
}

void AndroidFrontend::setCommitStringCallback(const CommitStringCallback &callback) {
    commitStringCallback = callback;
}

void AndroidFrontend::setPreeditCallback(const ClientPreeditCallback &callback) {
    preeditCallback = callback;
}

void AndroidFrontend::setInputPanelCallback(const InputPanelCallback &callback) {
    inputPanelCallback = callback;
}

void AndroidFrontend::setKeyEventCallback(const KeyEventCallback &callback) {
    keyEventCallback = callback;
}

void AndroidFrontend::setInputMethodChangeCallback(const InputMethodChangeCallback &callback) {
    imChangeCallback = callback;
}

void AndroidFrontend::setStatusAreaUpdateCallback(const StatusAreaUpdateCallback &callback) {
    statusAreaUpdateCallback = callback;
}

void AndroidFrontend::setDeleteSurroundingCallback(const DeleteSurroundingCallback &callback) {
    deleteSurroundingCallback = callback;
}

void AndroidFrontend::setToastCallback(const ToastCallback &callback) {
    toastCallback = callback;
}

void AndroidFrontend::setPagedCandidateCallback(const PagedCandidateCallback &callback) {
    pagedCandidateCallback = callback;
}

void AndroidFrontend::setSwitchInputMethodCallback(const SwitchInputMethodCallback &callback) {
    switchInputMethodCallback = callback;
}

InputMethodStatus AndroidFrontend::makeInputMethodStatus(InputContext *ic) {
    auto *entry = instance_->inputMethodEntry(ic);
    auto *engine = instance_->inputMethodEngine(ic);
    return {entry, engine, ic};
}

std::vector<ActionEntity> AndroidFrontend::makeStatusAreaActions(fcitx::InputContext *ic) {
    auto actions = std::vector<ActionEntity>();
    for (auto group: {fcitx::StatusGroup::BeforeInputMethod,
                      fcitx::StatusGroup::InputMethod,
                      fcitx::StatusGroup::AfterInputMethod}) {
        for (auto act: ic->statusArea().actions(group)) {
            actions.emplace_back(act, ic);
        }
    }
    return actions;
}

class AndroidFrontendFactory : public AddonFactory {
public:
    AddonInstance *create(AddonManager *manager) override {
        return new AndroidFrontend(manager->instance());
    }
};

} // namespace fcitx

FCITX_ADDON_FACTORY(fcitx::AndroidFrontendFactory)
