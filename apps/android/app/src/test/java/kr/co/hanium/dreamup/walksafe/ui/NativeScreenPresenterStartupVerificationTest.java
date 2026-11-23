package kr.co.hanium.dreamup.walksafe.ui;

import android.content.Context;
import android.view.View;
import android.widget.TextView;
import android.widget.Button;
import java.lang.reflect.*;
import org.junit.Test;
import static org.junit.Assert.*;

/** Runs the real presenter; controlled View setters, no Android window or device claim. */
public final class NativeScreenPresenterStartupVerificationTest {
    static class Status extends TextView {
        int visibility = View.GONE, color, accessibility; boolean clickable = true, focusable = true;
        CharSequence text = "", description = "";
        Status() { super((Context)null); }
        @Override public void setVisibility(int v) { visibility=v; }
        @Override public int getVisibility() { return visibility; }
        @Override public void setText(CharSequence t, BufferType b) { text=t; }
        @Override public CharSequence getText() { return text; }
        @Override public void setTextColor(int c) { color=c; }
        @Override public void setContentDescription(CharSequence t) { description=t; }
        @Override public CharSequence getContentDescription() { return description; }
        @Override public void setClickable(boolean v) { clickable=v; }
        @Override public void setFocusable(boolean v) { focusable=v; }
        @Override public void setImportantForAccessibility(int v) { accessibility=v; }
    }
    static class Action extends Button {
        int visibility = View.VISIBLE; boolean enabled = true;
        Action() { super((Context)null); }
        @Override public void setVisibility(int v) { visibility=v; }
        @Override public int getVisibility() { return visibility; }
        @Override public void setEnabled(boolean v) { enabled=v; }
    }
    static <T> T allocate(Class<T> type) throws Exception {
        Class<?> u=Class.forName("sun.misc.Unsafe"); Field f=u.getDeclaredField("theUnsafe");f.setAccessible(true);
        return type.cast(u.getMethod("allocateInstance",Class.class).invoke(f.get(null),type));
    }
    static void field(Object o,String n,Object v) throws Exception {
        Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);f.set(o,v);
    }
    @Test public void pendingIsAccessibleGrayTextAndNeverAnAction() throws Exception {
        Status status=new Status();Action action=new Action();
        OnboardingReadinessPanel panel=allocate(OnboardingReadinessPanel.class);
        field(panel,"postLoginDeviceCheckLiveStatusText",status);field(panel,"startupMetricPreflightButton",action);
        NativeScreenPresenter presenter=new NativeScreenPresenter(allocate(WalkSafeViewStyle.class));
        presenter.bindPanels(new NativeScreenPresenter.Panels(allocate(AccountAccessPanel.class),panel,
            allocate(SettingsPrivacyPanel.class),allocate(DestinationGuidancePanel.class),allocate(HomePanel.class)));
        presenter.renderStartupVerification(true);
        assertEquals("기기 점검을 확인하고 있습니다",status.text);
        assertEquals(status.text,status.description);
        assertEquals(View.VISIBLE,status.visibility); assertEquals(0xff666666,status.color);
        assertFalse(status.clickable);assertFalse(status.focusable);
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES,status.accessibility);
        assertEquals(View.GONE,action.visibility);assertFalse(action.enabled);
        status.text="기기 기능을 점검하고 있습니다";
        presenter.renderStartupVerification(false);
        assertEquals("A later actual check must not keep the startup accessibility label",status.text,status.description);
    }
}
