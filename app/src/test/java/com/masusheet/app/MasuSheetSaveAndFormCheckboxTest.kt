package com.masusheet.app

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.masusheet.app.bridge.InMemoryFallbackEngineGateway
import com.masusheet.app.bridge.MasuSheetNativeBridge
import com.masusheet.app.bridge.RustJniEngineGateway
import com.masusheet.app.canvas.MasuSheetNativeSheetContainer
import com.masusheet.app.canvas.resolveClickedCheckboxIndex
import com.masusheet.app.core.InlineCheckboxHelper
import com.masusheet.app.core.SpreadsheetI18n
import com.masusheet.app.model.SheetObjectKind
import com.masusheet.app.storage.MasuSheetPreferencesRepository
import com.masusheet.app.viewmodel.MasuSheetViewModel
import com.masusheet.app.viewmodel.onCompletePendingSave
import com.masusheet.app.viewmodel.onCreateNewBlankWorkbookSession
import com.masusheet.app.viewmodel.onOpenDocumentUri
import com.masusheet.app.viewmodel.onQuickSaveOrSaveAs
import com.masusheet.app.viewmodel.onSwitchOpenWorkbook
import com.masusheet.app.viewmodel.onToggleDarkTheme
import com.masusheet.app.viewmodel.onToggleFormCheckboxObject
import com.masusheet.app.viewmodel.onTriggerSave
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MasuSheetSaveAndFormCheckboxTest {

    private fun newViewModel(
        docGw: FakeDocumentIoGateway = FakeDocumentIoGateway(),
        useRealJni: Boolean = MasuSheetNativeBridge.isNativeLoaded,
        blank: Boolean = true
    ): MasuSheetViewModel {
        val prefs = MasuSheetPreferencesRepository(FakePreferenceStore())
        val engine = if (useRealJni && MasuSheetNativeBridge.isNativeLoaded) {
            RustJniEngineGateway()
        } else {
            InMemoryFallbackEngineGateway()
        }
        return MasuSheetViewModel(
            preferencesRepository = prefs,
            documentGateway = docGw,
            engineGateway = engine,
            startWithBlankWorkbook = blank
        )
    }

    @Test
    fun fix1_quickSave_fallsBackToSaveAsOnUnsavedSheet_thenOverwritesInOneTapAfterSaveAs() {
        val docGw = FakeDocumentIoGateway()
        val vm = newViewModel(docGw = docGw, blank = true)

        vm.onCommitCellEdit(0, 0, "Initial Value")
        assertTrue(vm.uiState.value.isDirty)

        // 1) Unsaved blank workbook has no sourceUri -> Save must fall back to Save As dialog
        val quickBeforeSaveAs = vm.onQuickSaveOrSaveAs()
        assertFalse("Unsaved sheet should open Save As dialog", quickBeforeSaveAs)
        assertTrue(vm.uiState.value.isSaveDialogVisible)

        // 2) Complete initial Save As to bind sourceUri
        val targetUri = "content://com.masusheet.test/documents/Report.xlsx"
        docGw.names[targetUri] = "Report.xlsx"
        assertTrue(vm.onCompletePendingSave(targetUri))
        assertFalse(vm.uiState.value.isSaveDialogVisible)
        assertFalse(vm.uiState.value.isDirty)
        val firstSavedBytes = docGw.files[targetUri]
        assertNotNull(firstSavedBytes)

        // 3) Modify sheet and tap Save (1-tap overwrite): must NOT open Save As dialog!
        vm.onCommitCellEdit(1, 0, "Updated In One Tap")
        assertTrue(vm.uiState.value.isDirty)

        val quickAfterSaveAs = vm.onQuickSaveOrSaveAs()
        assertTrue("Bound writable sourceUri must overwrite directly in 1 tap", quickAfterSaveAs)
        assertFalse("Save As dialog must remain closed on 1-tap Save", vm.uiState.value.isSaveDialogVisible)
        assertFalse("Workbook must be marked clean after 1-tap Save", vm.uiState.value.isDirty)
        val overwrittenBytes = docGw.files[targetUri]
        assertNotNull(overwrittenBytes)

        // 4) Explicit Save As (onTriggerSave / file.saveAs) must still open Save As dialog
        vm.onTriggerSave()
        assertTrue("Explicit Save As must always open Save As dialog", vm.uiState.value.isSaveDialogVisible)
        vm.onExecuteEngineCommand("file.saveAs", "{}")
        assertTrue(vm.uiState.value.isSaveDialogVisible)
    }

    @Test
    fun fix1_quickSave_overwritesOpenedFileDirectly_andFallsBackWhenReadOnly() {
        val docGw = FakeDocumentIoGateway()
        val seedVm = newViewModel(docGw = docGw, blank = true)
        seedVm.onCommitCellEdit(0, 0, "Original")
        seedVm.onTriggerSave()
        val openedUri = "content://com.masusheet.test/documents/OpenedForm.xlsx"
        docGw.names[openedUri] = "OpenedForm.xlsx"
        assertTrue(seedVm.onCompletePendingSave(openedUri))

        // Open existing file in a fresh ViewModel
        val vm = newViewModel(docGw = docGw, blank = true)
        assertTrue(vm.onOpenDocumentUri(openedUri))
        assertEquals("OpenedForm.xlsx", vm.uiState.value.workbookTitle)

        // Edit and execute file.save command -> 1-tap direct overwrite
        vm.onCommitCellEdit(0, 1, "Edited")
        vm.onExecuteEngineCommand("file.save", "{}")
        assertFalse(vm.uiState.value.isSaveDialogVisible)
        assertFalse(vm.uiState.value.isDirty)

        // Simulate read-only URI (writeBytes returns false) -> falls back to Save As dialog without losing edits
        docGw.failOnWrite = true
        vm.onCommitCellEdit(0, 2, "ReadOnlyEdit")
        val readOnlySave = vm.onQuickSaveOrSaveAs()
        assertFalse(readOnlySave)
        assertTrue("Read-only URI must safely fall back to Save As dialog", vm.uiState.value.isSaveDialogVisible)

        // Verify i18n labels for separated Save and Save As buttons
        assertEquals("💾 Save", SpreadsheetI18n.t("💾 上書き保存", true))
        assertEquals("📥 Save As", SpreadsheetI18n.t("📥 名前を付けて保存", true))
        assertEquals("💾 Save File", SpreadsheetI18n.t("💾 ファイル保存", true))
    }

    @Test
    fun fix2_inlineCheckbox_ignoresBlackSquareBullet_whilePreservingExcelCheckboxes() {
        // Japanese Excel section headers using U+25A0 BLACK SQUARE ('■') must NOT become checkboxes
        assertFalse(InlineCheckboxHelper.containsCheckbox("■保存データに関する注意点 (免責事項） ■"))
        assertFalse(InlineCheckboxHelper.containsCheckbox("■ 修理サービスご利用の注意点（免責事項） ■"))
        assertFalse(InlineCheckboxHelper.isCheckboxChar('■'))
        assertNull(InlineCheckboxHelper.toggleNthCheckbox("■見出し■", 0))

        // Genuine checkboxes ('□', '☐', '☑', '☒') remain 100% interactive
        val line = "□ 本体  □ ACアダプタ"
        assertTrue(InlineCheckboxHelper.containsCheckbox(line))
        val toggled0 = InlineCheckboxHelper.toggleNthCheckbox(line, 0)
        assertEquals("☑ 本体  □ ACアダプタ", toggled0)
        val toggledBack = InlineCheckboxHelper.toggleNthCheckbox(toggled0!!, 0)
        assertEquals("□ 本体  □ ACアダプタ", toggledBack)
    }

    @Test
    fun fix3_narrowCellStandaloneCheckboxWithLeadingSpaces_centersWithoutRightEdgeClipping() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val vm = newViewModel(blank = true)
        vm.onToggleDarkTheme() // test in Light mode (white sheet background)
        if (vm.uiState.value.isDarkTheme) vm.onToggleDarkTheme()
        vm.onResizeColumn(0, 18f) // Narrow 18pt column like G30:G32 in ASUS form
        vm.onResizeRow(0, 28f)
        vm.onCommitCellEdit(0, 0, "  □")

        val container = MasuSheetNativeSheetContainer(ctx, vm)
        container.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(480, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(320, android.view.View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 480, 320)
        container.bindState(vm.uiState.value)

        val grid = container.gridView
        val cellRect = grid.getCellScreenRect(0, 0)
        // Clicking the horizontal center of the narrow cell must hit checkbox index 0
        val hitIdx = grid.resolveClickedCheckboxIndex(0, 0, cellRect.centerX())
        assertEquals(0, hitIdx)

        // Render onto bitmap and verify both left and right strokes of the checkbox sit cleanly inside cellRect
        val bmp = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        grid.draw(canvas)

        val midY = cellRect.centerY().toInt()
        val innerLeft = (cellRect.left + 1f).toInt()
        val innerRight = (cellRect.right - 2f).toInt()
        var darkPixelsLeftHalf = 0
        var darkPixelsRightHalf = 0
        val centerX = cellRect.centerX().toInt()
        for (x in innerLeft..innerRight) {
            val px = bmp.getPixel(x, midY)
            val luma = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
            if (luma < 180.0) {
                if (x <= centerX) darkPixelsLeftHalf++ else darkPixelsRightHalf++
            }
        }
        assertTrue("Left border of checkbox should be drawn inside narrow cell", darkPixelsLeftHalf >= 1)
        assertTrue("Right border of checkbox must NOT be clipped off narrow cell right edge", darkPixelsRightHalf >= 1)
    }

    @Test
    fun fix4_unmergedSingleLineLeftAlignedText_overflowsAcrossEmptyRightCells_untilNonEmptyCell() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val vm = newViewModel(blank = true)
        if (vm.uiState.value.isDarkTheme) vm.onToggleDarkTheme()
        for (c in 0..8) {
            vm.onResizeColumn(c, 22f)
        }
        val longNote = "-修理見積に関しましては、承認後におきましても実作業の過程において追加費用が発生する場合がございます。"
        // Row 2 (C3): D3..I3 are empty -> must overflow rightward into D3 and E3!
        vm.onCommitCellEdit(2, 2, longNote)
        // Row 4 (C5): D5 has "STOP" -> must NOT overflow into E5 (wait: D5 has its own text, E5 empty after short D5)
        vm.onCommitCellEdit(4, 2, longNote)
        vm.onCommitCellEdit(4, 3, "X")

        val container = MasuSheetNativeSheetContainer(ctx, vm)
        container.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(640, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(360, android.view.View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 640, 360)
        container.bindState(vm.uiState.value)

        val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        container.gridView.draw(Canvas(bmp))

        val e3Rect = container.gridView.getCellScreenRect(2, 4) // Col E on overflow row
        val e5Rect = container.gridView.getCellScreenRect(4, 4) // Col E on blocked row (D5 == "X")

        fun countDarkInkInRect(r: android.graphics.RectF): Int {
            var count = 0
            val x0 = (r.left + 2f).toInt()
            val x1 = (r.right - 2f).toInt()
            val y0 = (r.top + 3f).toInt()
            val y1 = (r.bottom - 3f).toInt()
            for (y in y0..y1) {
                for (x in x0..x1) {
                    val px = bmp.getPixel(x, y)
                    val luma = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                    if (luma < 150.0) count++
                }
            }
            return count
        }

        val overflowInk = countDarkInkInRect(e3Rect)
        val blockedInk = countDarkInkInRect(e5Rect)
        assertTrue("Long unmerged text in C3 must overflow across empty D3 into E3 (ink=$overflowInk)", overflowInk > 10)
        assertEquals("Overflow from C5 must stop when D5 is non-empty", 0, blockedInk)
    }

    @Test
    fun fix5_excelFormControlCheckboxes_variantAAndVariantB_parseRenderToggleAndRoundTrip() {
        if (!MasuSheetNativeBridge.isNativeLoaded) return

        val docGw = FakeDocumentIoGateway()

        // --- Variant A: DrawingML compat Check Box shapes (no VML / controls) ---
        val variantAUri = "content://com.masusheet.test/documents/FormVariantA.xlsx"
        docGw.names[variantAUri] = "FormVariantA.xlsx"
        docGw.files[variantAUri] = buildSyntheticFormCheckboxXlsx(includeVmlControls = false)

        val vmA = newViewModel(docGw = docGw, useRealJni = true, blank = true)
        assertTrue(vmA.onOpenDocumentUri(variantAUri))
        val objsA = vmA.uiState.value.sheetObjects
        assertEquals("Variant A should extract 2 Form Control checkboxes", 2, objsA.size)
        val cb1A = objsA.first { it.title == "代引き" }
        val cb2A = objsA.first { it.title == "同意する" }
        assertEquals(SheetObjectKind.SHAPE, cb1A.kind)
        assertEquals("checkbox_unchecked", cb1A.subType)
        assertEquals("checkbox_unchecked", cb2A.subType)
        assertEquals(0xFFFFFF00.toInt(), cb2A.fillColor)

        // Toggle cb2A via ViewModel helper & verify Undo/Redo
        assertTrue(vmA.onToggleFormCheckboxObject(cb2A.id))
        assertEquals(
            "checkbox_checked",
            vmA.uiState.value.sheetObjects.first { it.id == cb2A.id }.subType
        )
        vmA.onExecuteEngineCommand("edit.undo", "{}")
        assertEquals(
            "checkbox_unchecked",
            vmA.uiState.value.sheetObjects.first { it.id == cb2A.id }.subType
        )
        assertTrue(vmA.onToggleFormCheckboxObject(cb2A.id))

        // 1-tap Save Variant A and reopen in a brand-new ViewModel (even stripping MasuSheet customXml to test pure OOXML!)
        assertTrue(vmA.onQuickSaveOrSaveAs())
        val savedPureOoxmlA = stripMasuSheetOverlayEntry(docGw.files[variantAUri]!!)
        val pureUriA = "content://com.masusheet.test/documents/PureOoxmlA.xlsx"
        docGw.names[pureUriA] = "PureOoxmlA.xlsx"
        docGw.files[pureUriA] = savedPureOoxmlA

        val vmAReopen = newViewModel(docGw = docGw, useRealJni = true, blank = true)
        assertTrue(vmAReopen.onOpenDocumentUri(pureUriA))
        val reopenedCb2A = vmAReopen.uiState.value.sheetObjects.first { it.title == "同意する" }
        assertEquals("Pure OOXML round-trip must preserve checked state", "checkbox_checked", reopenedCb2A.subType)

        // --- Variant B: Legacy Excel <controls> + ctrlProps + vmlDrawing1.vml ---
        val variantBUri = "content://com.masusheet.test/documents/FormVariantB.xlsx"
        docGw.names[variantBUri] = "FormVariantB.xlsx"
        docGw.files[variantBUri] = buildSyntheticFormCheckboxXlsx(includeVmlControls = true)

        val vmB = newViewModel(docGw = docGw, useRealJni = true, blank = true)
        assertTrue(vmB.onOpenDocumentUri(variantBUri))
        val objsB = vmB.uiState.value.sheetObjects
        assertEquals("Variant B should extract 2 deduplicated Form Control checkboxes", 2, objsB.size)
        val cb1B = objsB.first { it.title == "代引き" }
        val cb2B = objsB.first { it.title == "同意する" }
        assertEquals("checkbox_unchecked", cb1B.subType)
        assertEquals("Variant B ctrlProps/VML Checked=1 must import as checked", "checkbox_checked", cb2B.subType)
        assertEquals("Variant B VML fillcolor=#ffff00 must import as yellow", 0xFFFFFF00.toInt(), cb2B.fillColor)

        // Tap cb1B directly on MasuSheetNativeGridView canvas and verify single-tap toggle!
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (vmB.uiState.value.isDarkTheme) vmB.onToggleDarkTheme()
        val container = MasuSheetNativeSheetContainer(ctx, vmB)
        container.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 800, 600)
        container.bindState(vmB.uiState.value)

        val cb1Rect = container.gridView.getSheetObjectScreenRect(cb1B)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cb1Rect.centerX(), cb1Rect.centerY(), 0)
        val up = MotionEvent.obtain(now, now + 40L, MotionEvent.ACTION_UP, cb1Rect.centerX(), cb1Rect.centerY(), 0)
        container.gridView.dispatchTouchEvent(down)
        container.gridView.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()

        assertEquals(
            "Single tap on Form Control checkbox on canvas must toggle it to checked",
            "checkbox_checked",
            vmB.uiState.value.sheetObjects.first { it.id == cb1B.id }.subType
        )

        // Verify yellow #FFFF00 checkbox renders dark readable text (not white-on-yellow)
        val bmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        container.bindState(vmB.uiState.value)
        container.gridView.draw(Canvas(bmp))
        val cb2Rect = container.gridView.getSheetObjectScreenRect(
            vmB.uiState.value.sheetObjects.first { it.id == cb2B.id }
        )
        var darkLabelPixelsOnYellow = 0
        val labelStartX = (cb2Rect.left + 20f * container.resources.displayMetrics.density).toInt()
        val labelEndX = (cb2Rect.right - 3f).toInt().coerceAtLeast(labelStartX)
        for (y in (cb2Rect.top + 3f).toInt()..(cb2Rect.bottom - 3f).toInt()) {
            for (x in labelStartX..labelEndX) {
                val px = bmp.getPixel(x, y)
                val luma = 0.299 * Color.red(px) + 0.587 * Color.green(px) + 0.114 * Color.blue(px)
                if (luma < 90.0) darkLabelPixelsOnYellow++
            }
        }
        assertTrue(
            "Yellow #FFFF00 Form Control checkbox ('同意する') must draw dark readable label text",
            darkLabelPixelsOnYellow > 5
        )

        // Save Variant B and verify preserved ctrlProps & VML reflect the newly toggled cb1B checked state!
        assertTrue(vmB.onQuickSaveOrSaveAs())
        val savedPureB = stripMasuSheetOverlayEntry(docGw.files[variantBUri]!!)
        val pureUriB = "content://com.masusheet.test/documents/PureOoxmlB.xlsx"
        docGw.names[pureUriB] = "PureOoxmlB.xlsx"
        docGw.files[pureUriB] = savedPureB
        val vmBReopen = newViewModel(docGw = docGw, useRealJni = true, blank = true)
        assertTrue(vmBReopen.onOpenDocumentUri(pureUriB))
        assertEquals(
            "Variant B preserved ctrlProps/VML must update checked state on save",
            "checkbox_checked",
            vmBReopen.uiState.value.sheetObjects.first { it.title == "代引き" }.subType
        )
    }

    @Test
    fun auditRegression_rapidClicksOnFormCheckbox_dirtyTrackingAcrossSaveAndTabs_andMultiLineInlineCheckbox() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val docGw = FakeDocumentIoGateway()

        // 1) Bug B: Saved workbook with floating checkboxes + custom col width must stay clean (isDirty == false)
        //    across non-mutating commands (theme toggle, gridlines, sheet activate) and tab switches!
        val formUri = "content://com.masusheet.test/documents/AuditForm.xlsx"
        docGw.names[formUri] = "AuditForm.xlsx"
        if (MasuSheetNativeBridge.isNativeLoaded) {
            docGw.files[formUri] = buildSyntheticFormCheckboxXlsx(includeVmlControls = true)
            val vm = newViewModel(docGw = docGw, useRealJni = true, blank = true)
            assertTrue(vm.onOpenDocumentUri(formUri))
            assertFalse("Freshly opened workbook with checkboxes must not be dirty", vm.uiState.value.isDirty)

            // Non-mutating UI/navigation commands must NOT flip isDirty to true
            vm.onToggleDarkTheme()
            if (vm.uiState.value.isDarkTheme) vm.onToggleDarkTheme()
            vm.onSelectCell(2, 2)
            vm.onExecuteEngineCommand("view.interfaceScale", "{\"percent\":100}")
            assertFalse("Non-mutating view/selection commands must keep saved checkbox workbook clean", vm.uiState.value.isDirty)

            // Resize a column -> dirty -> 1-tap Save -> clean -> view/selection -> still clean!
            vm.onResizeColumn(0, 88f)
            assertTrue(vm.uiState.value.isDirty)
            assertTrue(vm.onQuickSaveOrSaveAs())
            assertFalse(vm.uiState.value.isDirty)
            vm.onSelectCell(1, 1)
            vm.onExecuteEngineCommand("view.interfaceScale", "{\"percent\":100}")
            assertFalse("Saved workbook with customColWidths + sheetObjects must remain clean", vm.uiState.value.isDirty)

            // Toggle checkbox -> dirty -> Undo -> restores clean state!
            val firstCb = vm.uiState.value.sheetObjects.first { it.isFormControlCheckbox }
            assertTrue(vm.onToggleFormCheckboxObject(firstCb.id))
            assertTrue(vm.uiState.value.isDirty)
            vm.onExecuteEngineCommand("edit.undo", "{}")
            assertFalse("Undoing checkbox toggle back to saved state must restore isDirty=false", vm.uiState.value.isDirty)

            // Multi-tab dirty isolation: dirty Book2.xlsx must NOT leak isDirty=true onto clean AuditForm.xlsx!
            val cleanTabId = vm.uiState.value.activeWorkbookId
            vm.onCreateNewBlankWorkbookSession()
            val dirtyTabId = vm.uiState.value.activeWorkbookId
            vm.onCommitCellEdit(0, 0, "Unsaved in tab 2")
            assertTrue(vm.uiState.value.isDirty)

            assertTrue(vm.onSwitchOpenWorkbook(cleanTabId))
            assertFalse("Switching from dirty tab to clean saved tab must show isDirty=false", vm.uiState.value.isDirty)
            assertTrue(vm.onSwitchOpenWorkbook(dirtyTabId))
            assertTrue("Switching back to dirty tab must preserve isDirty=true", vm.uiState.value.isDirty)
            assertTrue(vm.onSwitchOpenWorkbook(cleanTabId))

            // 2) Bug A: Rapid consecutive clicks (< 100ms apart, within 450ms double-click window) on a Form Control CheckBox
            //    must toggle ON -> OFF -> ON cleanly without selecting resize handles or opening in-object text editor!
            val container = MasuSheetNativeSheetContainer(ctx, vm)
            container.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, 800, 600)
            container.bindState(vm.uiState.value)

            val targetCb = vm.uiState.value.sheetObjects.first { it.title == "代引き" }
            assertEquals("checkbox_unchecked", targetCb.subType)
            val rect = container.gridView.getSheetObjectScreenRect(targetCb)
            val t0 = SystemClock.uptimeMillis()

            fun tapCheckboxAt(timeMs: Long) {
                val d = MotionEvent.obtain(timeMs, timeMs, MotionEvent.ACTION_DOWN, rect.centerX(), rect.centerY(), 0)
                val u = MotionEvent.obtain(timeMs, timeMs + 25L, MotionEvent.ACTION_UP, rect.centerX(), rect.centerY(), 0)
                container.gridView.dispatchTouchEvent(d)
                container.gridView.dispatchTouchEvent(u)
                d.recycle()
                u.recycle()
            }

            // Click 1 -> Checked
            tapCheckboxAt(t0)
            assertEquals("checkbox_checked", vm.uiState.value.sheetObjects.first { it.id == targetCb.id }.subType)
            assertNull("Form checkbox tap must not select resize handles", vm.uiState.value.selectedObjectId)
            assertNull("Form checkbox tap must not open text editor", container.editingObjectId)
            assertFalse(container.isEditingInCell)

            // Click 2 only 90ms later (inside 450ms double-click threshold!) -> Unchecked!
            tapCheckboxAt(t0 + 90L)
            assertEquals(
                "Rapid 2nd click within 450ms must uncheck checkbox instead of opening text editor",
                "checkbox_unchecked",
                vm.uiState.value.sheetObjects.first { it.id == targetCb.id }.subType
            )
            assertNull(vm.uiState.value.selectedObjectId)
            assertNull(container.editingObjectId)
            assertFalse(container.isEditingInCell)
        }

        // 3) Bug C: Multi-line cell ("\n") inline checkbox hit-testing with screenY
        val vmMulti = newViewModel(docGw = docGw, blank = true)
        vmMulti.onResizeColumn(0, 140f)
        vmMulti.onResizeRow(0, 72f)
        vmMulti.onCommitCellEdit(0, 0, "☐ 1行目\n☐ 2行目\n☐ 3行目")
        val multiContainer = MasuSheetNativeSheetContainer(ctx, vmMulti)
        multiContainer.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(480, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(320, android.view.View.MeasureSpec.EXACTLY)
        )
        multiContainer.layout(0, 0, 480, 320)
        multiContainer.bindState(vmMulti.uiState.value)

        val multiGrid = multiContainer.gridView
        val cRect = multiGrid.getCellScreenRect(0, 0)
        val boxX = cRect.left + 10f * multiContainer.resources.displayMetrics.density
        val topIdx = multiGrid.resolveClickedCheckboxIndex(0, 0, boxX, cRect.top + cRect.height() * 0.22f)
        val midIdx = multiGrid.resolveClickedCheckboxIndex(0, 0, boxX, cRect.centerY())
        val botIdx = multiGrid.resolveClickedCheckboxIndex(0, 0, boxX, cRect.top + cRect.height() * 0.78f)
        assertEquals("Top line click must resolve to checkbox 0", 0, topIdx)
        assertEquals("Middle line click must resolve to checkbox 1", 1, midIdx)
        assertEquals("Bottom line click must resolve to checkbox 2", 2, botIdx)

        // 4) Dynamic i18n status notice translations
        assertEquals("💾 Saved: Report.xlsx", SpreadsheetI18n.t("💾 上書き保存しました: Report.xlsx", true))
        assertEquals("☑ Checked '同意する'", SpreadsheetI18n.t("☑ チェックボックス「同意する」をONにしました", true))
        assertEquals("☐ Unchecked '同意する'", SpreadsheetI18n.t("☐ チェックボックス「同意する」をOFFにしました", true))
    }

    private fun stripMasuSheetOverlayEntry(xlsxBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(xlsxBytes)).use { zis ->
            ZipOutputStream(out).use { zos ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.name.equals("customXml/masusheet_objects_v1.xml", ignoreCase = true)) {
                        zos.putNextEntry(ZipEntry(entry.name))
                        zos.write(zis.readBytes())
                        zos.closeEntry()
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return out.toByteArray()
    }

    private fun buildSyntheticFormCheckboxXlsx(includeVmlControls: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            fun putXml(path: String, xml: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            val ctrlOverride = if (includeVmlControls) {
                """
                <Default Extension="vml" ContentType="application/vnd.openxmlformats-officedocument.vmlDrawing"/>
                <Override PartName="/xl/ctrlProps/ctrlProps1.xml" ContentType="application/vnd.ms-excel.controlproperties+xml"/>
                <Override PartName="/xl/ctrlProps/ctrlProps2.xml" ContentType="application/vnd.ms-excel.controlproperties+xml"/>
                """.trimIndent()
            } else {
                ""
            }
            putXml(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  $ctrlOverride
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                  <Override PartName="/xl/drawings/drawing1.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>
                </Types>"""
            )
            putXml(
                "_rels/.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>"""
            )
            putXml(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>
                </workbook>"""
            )
            putXml(
                "xl/_rels/workbook.xml.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>"""
            )

            val controlsBlock = if (includeVmlControls) {
                """<legacyDrawing r:id="rId2"/>
                <controls>
                  <mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
                    <mc:Choice Requires="x14">
                      <control shapeId="1025" r:id="rId3" name="代引き">
                        <controlPr altText="Check Box 1">
                          <anchor moveWithCells="true" sizeWithCells="false">
                            <from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>2</xdr:row><xdr:rowOff>0</xdr:rowOff></from>
                            <to><xdr:col>3</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>3</xdr:row><xdr:rowOff>19050</xdr:rowOff></to>
                          </anchor>
                        </controlPr>
                      </control>
                    </mc:Choice>
                  </mc:AlternateContent>
                  <mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
                    <mc:Choice Requires="x14">
                      <control shapeId="1026" r:id="rId4" name="同意する">
                        <controlPr altText="Check Box 37">
                          <anchor moveWithCells="true" sizeWithCells="false">
                            <from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>5</xdr:row><xdr:rowOff>0</xdr:rowOff></from>
                            <to><xdr:col>3</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>6</xdr:row><xdr:rowOff>28575</xdr:rowOff></to>
                          </anchor>
                        </controlPr>
                      </control>
                    </mc:Choice>
                  </mc:AlternateContent>
                </controls>"""
            } else {
                ""
            }

            putXml(
                "xl/worksheets/sheet1.xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                           xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                           xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing">
                  <sheetData>
                    <row r="1"><c r="A1" t="inlineStr"><is><t>Header</t></is></c></row>
                  </sheetData>
                  <drawing r:id="rId1"/>
                  $controlsBlock
                </worksheet>"""
            )

            val extraSheetRels = if (includeVmlControls) {
                """
                <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/vmlDrawing" Target="../drawings/vmlDrawing1.vml"/>
                <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/ctrlProp" Target="../ctrlProps/ctrlProps1.xml"/>
                <Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/ctrlProp" Target="../ctrlProps/ctrlProps2.xml"/>
                """.trimIndent()
            } else {
                ""
            }
            putXml(
                "xl/worksheets/_rels/sheet1.xml.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing" Target="../drawings/drawing1.xml"/>
                  $extraSheetRels
                </Relationships>"""
            )

            if (includeVmlControls) {
                putXml(
                    "xl/drawings/drawing1.xml",
                    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing"
                              xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                              xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
                      <mc:AlternateContent>
                        <mc:Choice Requires="a14">
                          <xdr:twoCellAnchor editAs="oneCell">
                            <xdr:from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>2</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from>
                            <xdr:to><xdr:col>3</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>3</xdr:row><xdr:rowOff>19050</xdr:rowOff></xdr:to>
                            <xdr:sp><xdr:nvSpPr><xdr:cNvPr id="1025" name="Check Box 1" descr="代引き" hidden="0"/><xdr:cNvSpPr/></xdr:nvSpPr>
                              <xdr:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></xdr:spPr>
                              <xdr:txBody><a:bodyPr anchor="ctr"/><a:p><a:r><a:t>代引き</a:t></a:r></a:p></xdr:txBody>
                            </xdr:sp><xdr:clientData/>
                          </xdr:twoCellAnchor>
                        </mc:Choice>
                      </mc:AlternateContent>
                      <mc:AlternateContent>
                        <mc:Choice Requires="a14">
                          <xdr:twoCellAnchor editAs="oneCell">
                            <xdr:from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>5</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from>
                            <xdr:to><xdr:col>3</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>6</xdr:row><xdr:rowOff>28575</xdr:rowOff></xdr:to>
                            <xdr:sp><xdr:nvSpPr><xdr:cNvPr id="1026" name="Check Box 37" descr="同意する" hidden="0"/><xdr:cNvSpPr/></xdr:nvSpPr>
                              <xdr:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></xdr:spPr>
                              <xdr:txBody><a:bodyPr anchor="ctr"/><a:p><a:r><a:t>同意する</a:t></a:r></a:p></xdr:txBody>
                            </xdr:sp><xdr:clientData/>
                          </xdr:twoCellAnchor>
                        </mc:Choice>
                      </mc:AlternateContent>
                    </xdr:wsDr>"""
                )
                putXml(
                    "xl/ctrlProps/ctrlProps1.xml",
                    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <formControlPr xmlns="http://schemas.microsoft.com/office/spreadsheetml/2009/9/main" objectType="CheckBox" autoLine="false" print="true" lockText="1" noThreeD="1"/>"""
                )
                putXml(
                    "xl/ctrlProps/ctrlProps2.xml",
                    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <formControlPr xmlns="http://schemas.microsoft.com/office/spreadsheetml/2009/9/main" objectType="CheckBox" checked="Checked" autoLine="false" print="true" lockText="1" noThreeD="1"/>"""
                )
                putXml(
                    "xl/drawings/vmlDrawing1.vml",
                    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <xml xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:x="urn:schemas-microsoft-com:office:excel">
                      <v:shape o:spid="_x0000_s1025" id="Check Box 1" filled="f" style="position:absolute;margin-left:48pt;margin-top:30pt;width:96pt;height:18pt">
                        <v:textbox><div><font>代引き</font></div></v:textbox>
                        <x:ClientData ObjectType="Checkbox"><x:Anchor>1, 0, 2, 0, 3, 0, 3, 2</x:Anchor><x:NoThreeD/></x:ClientData>
                      </v:shape>
                      <v:shape o:spid="_x0000_s1026" id="Check Box 37" fillcolor="#ffff00" style="position:absolute;margin-left:48pt;margin-top:75pt;width:96pt;height:21pt">
                        <v:textbox><div><font>同意する</font></div></v:textbox>
                        <x:ClientData ObjectType="Checkbox"><x:Anchor>1, 0, 5, 0, 3, 0, 6, 3</x:Anchor><x:Checked>1</x:Checked><x:NoThreeD/></x:ClientData>
                      </v:shape>
                    </xml>"""
                )
            } else {
                putXml(
                    "xl/drawings/drawing1.xml",
                    """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing"
                              xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                      <xdr:oneCellAnchor>
                        <xdr:from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>2</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from>
                        <xdr:ext cx="1219200" cy="228600"/>
                        <xdr:sp macro="" textlink="">
                          <xdr:nvSpPr><xdr:cNvPr hidden="1" id="1025" name="Check Box 1"><a:extLst><a:ext uri="{63B3BB69-23CF-44E3-9099-C40C66FF867C}"/></a:extLst></xdr:cNvPr><xdr:cNvSpPr/></xdr:nvSpPr>
                          <xdr:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1219200" cy="228600"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/><a:ln><a:noFill/></a:ln></xdr:spPr>
                          <xdr:txBody><a:bodyPr wrap="square" anchor="ctr"/><a:lstStyle/><a:p><a:pPr algn="l"/><a:r><a:rPr lang="ja-JP" sz="900"/><a:t>代引き</a:t></a:r></a:p></xdr:txBody>
                        </xdr:sp><xdr:clientData/>
                      </xdr:oneCellAnchor>
                      <xdr:oneCellAnchor>
                        <xdr:from><xdr:col>1</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>5</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from>
                        <xdr:ext cx="1219200" cy="266700"/>
                        <xdr:sp macro="" textlink="">
                          <xdr:nvSpPr><xdr:cNvPr hidden="1" id="1026" name="Check Box 37"><a:extLst><a:ext uri="{63B3BB69-23CF-44E3-9099-C40C66FF867C}"/></a:extLst></xdr:cNvPr><xdr:cNvSpPr/></xdr:nvSpPr>
                          <xdr:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1219200" cy="266700"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="FFFF00"/></a:solidFill><a:ln><a:noFill/></a:ln></xdr:spPr>
                          <xdr:txBody><a:bodyPr wrap="square" anchor="ctr"/><a:lstStyle/><a:p><a:pPr algn="l"/><a:r><a:rPr lang="ja-JP" sz="900"/><a:t>同意する</a:t></a:r></a:p></xdr:txBody>
                        </xdr:sp><xdr:clientData/>
                      </xdr:oneCellAnchor>
                    </xdr:wsDr>"""
                )
            }
        }
        return out.toByteArray()
    }
}
