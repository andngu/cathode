package dev.cathode.bridge.accessibility

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleMapperTest {

    @Test
    fun mapsCommonAndroidAndLeanbackClassesToNormalizedRoles() {
        assertEquals("button", RoleMapper.mapRole("android.widget.Button"))
        assertEquals("button", RoleMapper.mapRole("android.widget.ImageButton"))
        assertEquals("textbox", RoleMapper.mapRole("android.widget.EditText"))
        assertEquals("textbox", RoleMapper.mapRole("android.view.View", isEditable = true))
        assertEquals("checkbox", RoleMapper.mapRole("android.widget.CheckBox"))
        assertEquals("switch", RoleMapper.mapRole("androidx.appcompat.widget.SwitchCompat"))
        assertEquals("radio", RoleMapper.mapRole("android.widget.RadioButton"))
        assertEquals("list", RoleMapper.mapRole("androidx.leanback.widget.HorizontalGridView"))
        assertEquals("list", RoleMapper.mapRole("androidx.recyclerview.widget.RecyclerView"))
        assertEquals("text", RoleMapper.mapRole("android.widget.TextView"))
        assertEquals("checkbox", RoleMapper.mapRole("android.widget.TextView", isCheckable = true))
        assertEquals("image", RoleMapper.mapRole("android.widget.ImageView"))
        assertEquals("container", RoleMapper.mapRole("android.widget.FrameLayout"))
        assertEquals("view", RoleMapper.mapRole(null))
    }
}
