package org.mobileagent.v2.app

import android.R.id.accessibilityActionImeEnter
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class Mode1GestureActuatorTest {
    @Test
    fun writesToTheUniqueVisibleMatchWhenTheCapturedNodeCannotRefresh() {
        val captured = Node(isEditable = true, refreshSucceeds = false, matchesCapture = true)
        val replacement = Node(isEditable = true, isFocused = true, matchesCapture = true)
        val hiddenMatch = Node(isEditable = true, isVisibleToUser = false, matchesCapture = true)
        val otherWindowMatch = Node(isEditable = true, windowId = 8, matchesCapture = true)
        val root = Node(children = listOf(Node(children = listOf(replacement)), hiddenMatch, otherWindowMatch))

        assertTrue(executeCaptured(captured, { root }).executed)
        assertEquals(listOf(ACTION_SET_TEXT), replacement.actions)
        assertEquals("sample query", replacement.writtenText)
        for (node in listOf(captured, hiddenMatch, otherWindowMatch)) {
            assertTrue(node.actions.isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 2])
    fun refusesStaleTargetsWithoutExactlyOneMatch(matchCount: Int) {
        val captured = Node(isEditable = true, refreshSucceeds = false)
        val candidates = List(matchCount) { Node(isEditable = true, matchesCapture = true) }
        val root = Node(children = candidates + Node(isEditable = true))
        val reasons = mutableListOf<String>()

        assertEquals(
            ActionExecutionResult(false, "accessibility target changed"),
            executeCaptured(captured, { root }, reasons::add),
        )
        assertEquals(listOf("refresh_failed_unresolved"), reasons)
        assertTrue((candidates + captured).all { it.actions.isEmpty() })
    }

    @Test
    fun refusesStaleTargetsWhenTheWindowSearchCannotProveAUniqueTarget() {
        val captured = Node(isEditable = true, refreshSucceeds = false)
        val replacement = Node(isEditable = true, matchesCapture = true)
        val otherPackageMatch = Node(isEditable = true, packageName = "other.app", matchesCapture = true)
        val roots = listOf(
            Node(children = listOf(replacement, null)),
            Node(windowId = 8, children = listOf(replacement)),
            Node(children = listOf(otherPackageMatch)),
            Node(children = listOf(replacement, otherPackageMatch)),
        )

        for (root in roots) {
            val reasons = mutableListOf<String>()
            assertEquals(
                ActionExecutionResult(false, "accessibility target changed"),
                executeCaptured(captured, { root }, reasons::add),
            )
            assertEquals(listOf("refresh_failed_unresolved"), reasons)
        }
        assertTrue(captured.actions.isEmpty())
        assertTrue(replacement.actions.isEmpty())
        assertTrue(otherPackageMatch.actions.isEmpty())
    }

    @Test
    fun refreshedTargetsStillRequireVisibilityAndAnExactMatch() {
        val cases = listOf(
            Node(isEditable = true, isVisibleToUser = false, matchesCapture = true) to "not_visible",
            Node(isEditable = true) to "mismatch",
        )

        for ((captured, reason) in cases) {
            val reasons = mutableListOf<String>()
            assertEquals(
                ActionExecutionResult(false, "accessibility target changed"),
                executeCaptured(captured, { error("refresh succeeded") }, reasons::add),
            )
            assertEquals(listOf(reason), reasons)
            assertTrue(captured.actions.isEmpty())
        }
    }

    @Test
    fun writesToTheUniqueVisibleEditableDescendantOfANonEditableNode() {
        val editable = Node(isEditable = true, focusAccepted = false)
        val hidden = Node(isEditable = true, isVisibleToUser = false)
        val wrapper = Node(children = listOf(hidden, Node(children = listOf(editable))))

        assertTrue(execute(wrapper).executed)
        assertEquals(listOf(ACTION_FOCUS, ACTION_SET_TEXT), editable.actions)
        assertEquals("sample query", editable.writtenText)
        assertTrue(wrapper.actions.isEmpty())
        assertTrue(hidden.actions.isEmpty())
    }

    @Test
    fun writesToSameWindowInputFocusWhenNoNodeWasProposed() {
        val focused = Node(isEditable = true, isFocused = true)

        assertTrue(execute(node = null, findFocus = { focused }).executed)
        assertEquals(listOf(ACTION_SET_TEXT), focused.actions)
        assertEquals("sample query", focused.writtenText)
    }

    @Test
    fun refusesUnavailableOrOutOfScopeInputFocus() {
        val candidates = listOf(
            null,
            Node(isEditable = true, windowId = 8),
            Node(isEditable = true, packageName = "other.app"),
            Node(isEditable = true, isVisibleToUser = false),
            Node(isFocused = true),
        )

        for (candidate in candidates) {
            assertNoEditableTarget(execute(node = null, findFocus = { candidate }) {
                error("unverified input focus must not dispatch")
            })
        }
    }

    @Test
    fun refusesAnExplicitWrapperWithoutAUniqueSameWindowEditableDescendant() {
        val editable = Node(isEditable = true)
        val wrappers = listOf(
            Node(),
            Node(children = listOf(Node(isEditable = true, windowId = 8))),
            Node(children = listOf(Node(isEditable = true, packageName = "other.app"))),
            Node(children = listOf(editable, Node(children = listOf(Node(isEditable = true))))),
            Node(children = listOf(editable, null)),
        )

        for (wrapper in wrappers) {
            assertNoEditableTarget(execute(wrapper) { error("unresolved wrapper must not dispatch") })
        }
    }

    @Test
    fun interruptedFocusDispatchPreventsWriting() {
        val editable = Node(isEditable = true)
        val interrupted = ActionExecutionResult(false, "sync action interrupted by emergency stop", outcomeUnknown = true)

        val result = execute(editable) { action ->
            assertTrue(action())
            interrupted
        }

        assertEquals(interrupted, result)
        assertEquals(listOf(ACTION_FOCUS), editable.actions)
    }

    @Test
    fun submitsOnceAfterWritingToARecognizedSearchField() {
        val fields = listOf(
            searchNode(hintText = "搜索商家、商品名称"),
            searchNode(viewIdResourceName = "com.example:id/search_input"),
            searchNode(contentDescription = "找店"),
        )

        for (field in fields) {
            val result = execute(field, text = "冰美式")
            assertEquals(ActionExecutionResult(true, "search_submit_succeeded"), result)
            assertEquals(listOf(ACTION_SET_TEXT, accessibilityActionImeEnter), field.actions)
            assertEquals("冰美式", field.writtenText)
        }
    }

    @Test
    fun localSearchHintsAllowEnterOnlyWhenConflictingLabelsAreAbsent() {
        for (hint in listOf("Buscar productos", "Rechercher un produit", "Produkte suchen", "商品を検索",
            "상품 검색", "بحث المنتجات", "Поиск товара", "Pesquisar produtos", "สินค้าค้นหา")) {
            val field = searchNode(hintText = hint)
            assertEquals("search_submit_succeeded", execute(field).detail, hint)
        }
        for (label in listOf("Enviar mensaje", "Mot de passe", "Zahlungsbetrag", "Betrag", "金額", "メッセージを送信",
            "비밀번호", "결제 금액", "رمز التحقق", "Пароль", "Enviar mensagem", "Valor")) {
            val field = searchNode(hintText = "Buscar", contentDescription = label)
            assertEquals("search_submit_skipped", execute(field).detail, label)
        }
        val mixed = searchNode(viewIdResourceName = "com.example:id/buscar_contraseña")
        assertEquals("search_submit_skipped", execute(mixed).detail)
        assertEquals("search_submit_skipped", execute(searchNode(hintText = "検索"), text = "今すぐ支払う").detail)
    }

    @Test
    fun onlyWritesToNonSearchOrSensitiveFieldsEvenWhenEnterIsAdvertised() {
        val fields = listOf(
            searchNode(hintText = "搜索", viewIdResourceName = "com.example:id/chat_input"),
            searchNode(hintText = "发表评论", viewIdResourceName = "com.example:id/search_input"),
            searchNode(hintText = "搜索", contentDescription = "回复消息"),
            searchNode(hintText = "搜索", contentDescription = "付款金额"),
            searchNode(hintText = "搜索", contentDescription = "填写地址"),
            searchNode(hintText = "验证码", viewIdResourceName = "com.example:id/search_input"),
            searchNode(viewIdResourceName = "com.example.search:id/input"),
            searchNode(viewIdResourceName = "com.example:id/research_note"),
            searchNode(hintText = "搜索", isPassword = true),
            searchNode(hintText = "搜索", isMultiLine = true),
            searchNode(hintText = "搜索", isDataSensitive = true),
        )
        for (field in fields) {
            assertEquals(ActionExecutionResult(true, "search_submit_skipped"), execute(field))
            assertEquals(listOf(ACTION_SET_TEXT), field.actions)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
        InputType.TYPE_CLASS_PHONE,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE,
    ])
    fun onlyWritesWhenTheInputTypeIsUnsuitable(inputType: Int) {
        val field = searchNode(hintText = "搜索商品", inputType = inputType)

        assertEquals(ActionExecutionResult(true, "search_submit_skipped"), execute(field))
        assertEquals(listOf(ACTION_SET_TEXT), field.actions)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "冰咖啡\n拿铁", "拿铁\u2028咖啡", "微信转账", "查一下付款记录", "fund transfer", "ＰＡＹ"])
    fun onlyWritesWhenTheTextIsUnsuitable(text: String) {
        val field = searchNode(hintText = "搜索")

        assertEquals(ActionExecutionResult(true, "search_submit_skipped"), execute(field, text = text))
        assertEquals(listOf(ACTION_SET_TEXT), field.actions)
        assertEquals(text, field.writtenText)
    }

    @Test
    fun refusedOrUnavailableEnterPreservesTheSuccessfulWrite() {
        val refused = searchNode(hintText = "搜索", enterAccepted = false)
        val unsupported = searchNode(hintText = "搜索", supportsEnter = false)
        val stale = searchNode(hintText = "搜索", refreshSucceeds = false)

        assertEquals(ActionExecutionResult(true, "search_submit_rejected"), execute(refused))
        assertEquals(listOf(ACTION_SET_TEXT, accessibilityActionImeEnter), refused.actions)
        for (field in listOf(unsupported, stale)) {
            assertEquals(ActionExecutionResult(true, "search_submit_skipped"), execute(field))
            assertEquals(listOf(ACTION_SET_TEXT), field.actions)
        }
    }

    @Test
    fun failedTextWriteNeverAttemptsEnter() {
        val field = searchNode(hintText = "搜索", setTextAccepted = false)

        assertFalse(execute(field).executed)
        assertEquals(listOf(ACTION_SET_TEXT), field.actions)
    }

    @Test
    fun emergencyStopBeforeEnterPreservesTextAndRefusesTheSecondDispatch() {
        val field = searchNode(hintText = "搜索")
        val bus = EmergencyStopBus()
        val generation = checkNotNull(bus.dispatchGeneration())
        val result = execute(field, canSubmitSearch = {
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            true
        }) { action ->
            val outcome = bus.withSyncDispatchGuard(generation, action)
            if (outcome.admitted) ActionExecutionResult(outcome.value == true)
            else ActionExecutionResult(false, "halted by emergency stop")
        }

        assertEquals(ActionExecutionResult(true, "search_submit_skipped"), result)
        assertEquals(listOf(ACTION_SET_TEXT), field.actions)
    }

    @Test
    fun capturedSensitiveProtectedAndFinancialContextsNeverSubmitSearch() {
        val search = PrunedNode("search", bounds = RectPx(10, 10, 90, 40), editable = true)
        val scope = ObservedSurface(
            "capture", 0L, ExecutionMode.MODE_1_ACCESSIBILITY, "target.app",
            viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false,
            nodes = listOf(search), surfaceFingerprint = "fingerprint",
        )
        val proposal = ActionProposal(
            "type", "session", scope.captureId, 100L, ActionKind.TYPE_TEXT, nodeId = search.nodeId,
            text = "咖啡", expectedSurfaceFingerprint = scope.surfaceFingerprint,
        )
        val verifier = Gate2ActionVerifier(object : Clock {
            override fun monotonicNanos() = 1L
        })
        val blocked = listOf(
            scope.copy(nodes = listOf(search.copy(sensitive = true))),
            scope.copy(isSecureFlagSuspected = true),
            scope.copy(coverageIncomplete = true),
            scope.copy(localRiskNodes = listOf(PrunedNode("payment", text = "应付金额", bounds = RectPx(10, 45, 90, 60)))),
        )
        assertTrue(verifier.allowsSearchSubmit(scope, proposal, search))
        for (surface in blocked) {
            val field = searchNode(hintText = "搜索商品")
            val result = execute(field, canSubmitSearch = {
                verifier.allowsSearchSubmit(surface, proposal, surface.nodeById(search.nodeId))
            })
            assertEquals(ActionExecutionResult(true, "search_submit_skipped"), result)
            assertEquals(listOf(ACTION_SET_TEXT), field.actions)
        }
    }

    private fun assertNoEditableTarget(result: ActionExecutionResult) {
        assertFalse(result.executed)
        assertEquals("editable target and text are required", result.detail)
    }

    private fun execute(
        node: TextInputNode?,
        findFocus: () -> TextInputNode? = { error("an explicit target must stay within its subtree") },
        text: String = "sample query",
        canSubmitSearch: () -> Boolean = { true },
        dispatch: (() -> Boolean) -> ActionExecutionResult = { ActionExecutionResult(it()) },
    ): ActionExecutionResult = executeTextAction(node, text, 7, "target.app", findFocus, canSubmitSearch, dispatch)

    private fun executeCaptured(
        captured: Node,
        readRoot: () -> Node?,
        onTargetChanged: (String) -> Unit = { error(it) },
    ): ActionExecutionResult = executeWithVerifiedTarget(
        nativeNode = captured,
        refresh = Node::refreshSucceeds,
        isVisible = Node::isVisibleToUser,
        matches = Node::matchesCapture,
        findReplacement = { matches ->
            readRoot()?.takeIf { it.packageName == "target.app" }?.let { root ->
                findUniqueMatchingNode(
                    root = root,
                    isInWindow = { it.windowId == 7 },
                    childCount = Node::childCount,
                    getChild = Node::getChild,
                    matches = matches,
                )?.takeIf { it.packageName == "target.app" }
            }
        },
        onTargetChanged = onTargetChanged,
        dispatch = { execute(it) },
    )

    private fun searchNode(
        hintText: String? = null,
        viewIdResourceName: String? = null,
        contentDescription: String? = null,
        isPassword: Boolean = false,
        isMultiLine: Boolean = false,
        isDataSensitive: Boolean = false,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        supportsEnter: Boolean = true,
        enterAccepted: Boolean = true,
        refreshSucceeds: Boolean = true,
        setTextAccepted: Boolean = true,
    ) = Node(
        isEditable = true,
        isFocused = true,
        hintText = hintText,
        viewIdResourceName = viewIdResourceName,
        contentDescription = contentDescription,
        isPassword = isPassword,
        isMultiLine = isMultiLine,
        isDataSensitive = isDataSensitive,
        inputType = inputType,
        supportsEnter = supportsEnter,
        enterAccepted = enterAccepted,
        refreshSucceeds = refreshSucceeds,
        setTextAccepted = setTextAccepted,
    )

    private class Node(
        override val isEditable: Boolean = false,
        override val isVisibleToUser: Boolean = true,
        override val isFocused: Boolean = false,
        override val windowId: Int = 7,
        override val packageName: String = "target.app",
        private val children: List<Node?> = emptyList(),
        private val focusAccepted: Boolean = true,
        val refreshSucceeds: Boolean = true,
        val matchesCapture: Boolean = false,
        override val isPassword: Boolean = false,
        override val isMultiLine: Boolean = false,
        override val isDataSensitive: Boolean = false,
        override val inputType: Int = InputType.TYPE_CLASS_TEXT,
        override val hintText: String? = null,
        override val viewIdResourceName: String? = null,
        override val contentDescription: String? = null,
        private val supportsEnter: Boolean = false,
        private val enterAccepted: Boolean = true,
        private val setTextAccepted: Boolean = true,
    ) : TextInputNode {
        val actions = mutableListOf<Int>()
        var writtenText: String? = null
            private set
        override val childCount get() = children.size

        override fun getChild(index: Int) = children[index]

        override fun requestFocus(): Boolean {
            actions += ACTION_FOCUS
            return focusAccepted
        }

        override fun setText(text: String): Boolean {
            actions += ACTION_SET_TEXT
            writtenText = text
            return setTextAccepted
        }

        override fun refresh() = refreshSucceeds

        override fun imeEnterAction(): (() -> Boolean)? = if (supportsEnter) {
            {
                actions += accessibilityActionImeEnter
                enterAccepted
            }
        } else null
    }
}
