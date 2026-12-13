package com.termux.app.terminal;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.theme.NightMode;
import com.termux.shared.theme.ThemeUtils;
import com.termux.terminal.TerminalSession;

import java.util.List;

public class TermuxSessionsListViewController extends ArrayAdapter<TermuxSession>
    implements AdapterView.OnItemClickListener, AdapterView.OnItemLongClickListener {

    final TermuxActivity mActivity;

    public TermuxSessionsListViewController(TermuxActivity activity, List<TermuxSession> sessionList) {
        super(activity.getApplicationContext(), R.layout.item_terminal_sessions_list, sessionList);
        this.mActivity = activity;
    }

    @SuppressLint("SetTextI18n")
    @NonNull
    @Override
    public View getView(int position, View convertView, @NonNull ViewGroup parent) {
        View sessionRowView = convertView;
        if (sessionRowView == null) {
            LayoutInflater inflater = mActivity.getLayoutInflater();
            sessionRowView = inflater.inflate(R.layout.item_terminal_sessions_list, parent, false);
        }

        TextView sessionTitleView = sessionRowView.findViewById(R.id.session_title);
        ImageButton deleteButton = sessionRowView.findViewById(R.id.delete_session_button);

        TermuxSession termuxSession = getItem(position);
        TerminalSession sessionAtRow = termuxSession != null ? termuxSession.getTerminalSession() : null;
        if (sessionAtRow == null) {
            sessionTitleView.setText("null session");
            if (deleteButton != null) deleteButton.setVisibility(View.GONE);
            return sessionRowView;
        }

        boolean shouldEnableDarkTheme = ThemeUtils.shouldEnableDarkTheme(mActivity, NightMode.getAppNightMode().getName());
        if (shouldEnableDarkTheme) {
            sessionRowView.setBackground(
                ContextCompat.getDrawable(mActivity, R.drawable.session_background_black_selected)
            );
        } else {
            sessionRowView.setBackground(
                ContextCompat.getDrawable(mActivity, R.drawable.session_background_selected)
            );
        }

        String name = sessionAtRow.mSessionName;
        String displayLabel = TextUtils.isEmpty(name) ? String.valueOf(position + 1) : ((position + 1) + " · " + name);
        sessionTitleView.setText(displayLabel);

        boolean sessionRunning = sessionAtRow.isRunning();
        if (sessionRunning) {
            sessionTitleView.setPaintFlags(sessionTitleView.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
        } else {
            sessionTitleView.setPaintFlags(sessionTitleView.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }

        int defaultColor = shouldEnableDarkTheme ? Color.WHITE : Color.BLACK;
        int color = sessionRunning || sessionAtRow.getExitStatus() == 0 ? defaultColor : Color.RED;
        sessionTitleView.setTextColor(color);

        if (deleteButton != null) {
            deleteButton.setVisibility(View.VISIBLE);
            deleteButton.setColorFilter(defaultColor);
            final TerminalSession targetSession = sessionAtRow;
            final int displayNumber = position + 1;
            deleteButton.setOnClickListener(v -> confirmAndDeleteSession(targetSession, displayNumber));
        }

        return sessionRowView;
    }

    private void confirmAndDeleteSession(final TerminalSession sessionToDelete, final int sessionNumber) {
        new AlertDialog.Builder(mActivity)
            .setTitle("Удалить сессию " + sessionNumber + "?")
            .setPositiveButton("Удалить", (dialog, which) -> deleteSession(sessionToDelete))
            .setNegativeButton("Отмена", null)
            .show();
    }

    private void deleteSession(TerminalSession sessionToDelete) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null || sessionToDelete == null) return;
        sessionToDelete.finishIfRunning();
        int idx = service.removeTermuxSession(sessionToDelete);
        if (service.getTermuxSessionsSize() == 0) {
            mActivity.finishActivityIfNotFinishing();
        } else {
            int nextIdx = Math.max(0, Math.min(idx, service.getTermuxSessionsSize() - 1));
            TermuxSession next = service.getTermuxSession(nextIdx);
            if (next != null && mActivity.getTermuxTerminalSessionClient() != null) {
                mActivity.getTermuxTerminalSessionClient().setCurrentSession(next.getTerminalSession());
            }
            notifyDataSetChanged();
        }
    }

    @Override
    public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
        TermuxSession clickedSession = getItem(position);
        if (clickedSession == null) return;
        mActivity.getTermuxTerminalSessionClient().setCurrentSession(clickedSession.getTerminalSession());
        mActivity.getDrawer().closeDrawers();
    }

    @Override
    public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
        final TermuxSession selectedSession = getItem(position);
        if (selectedSession == null) return false;
        mActivity.getTermuxTerminalSessionClient().renameSession(selectedSession.getTerminalSession());
        return true;
    }
}
