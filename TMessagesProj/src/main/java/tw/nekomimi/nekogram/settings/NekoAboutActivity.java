package tw.nekomimi.nekogram.settings;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.ProfileActivity;

import kotlin.Unit;
import tw.nekomimi.nekogram.DatacenterActivity;
import tw.nekomimi.nekogram.helpers.remote.UpdateHelper;
import tw.nekomimi.nekogram.helpers.update.GitHubReleaseUpdater;
import tw.nekomimi.nekogram.ui.BottomBuilder;
import tw.nekomimi.nekogram.ui.cells.HeaderCell;
import tw.nekomimi.nekogram.utils.AndroidUtil;
import xyz.nextalone.nagram.NaConfig;

public class NekoAboutActivity extends BaseNekoSettingsActivity {

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    private int infoHeaderRow;
    private int versionRow;
    private int updatesRow;
    private int toggleLogsRow;
    private int sendLogsRow;
    private int clearLogsRow;
    private int donateInfoRow;

    private int linksHeaderRow;
    private int forkChannelRow;
    private int xChannelRow;
    private int channelTipsRow;
    private int sourceCodeRow;
    private int datacenterStatusRow;
    private int linksShadowRow;

    // Personal build links, shown when the GitHub releases updater is enabled
    private int personalInfoShadowRow;
    private int personalReleasesRow;
    private int personalForkRow;

    private static final String PERSONAL_FORK_URL = "https://github.com/oviron/NagramXF";
    private static final String UPSTREAM_URL = "https://github.com/Keeperorowner/NagramXF";

    @Override
    protected void updateRows() {
        super.updateRows();

        infoHeaderRow = addRow();
        versionRow = addRow();
        updatesRow = addRow();
        toggleLogsRow = addRow();
        if (BuildVars.LOGS_ENABLED) {
            sendLogsRow = addRow();
            clearLogsRow = addRow();
        } else {
            sendLogsRow = -1;
            clearLogsRow = -1;
        }
        if (GitHubReleaseUpdater.isEnabled()) {
            donateInfoRow = -1;
            personalInfoShadowRow = addRow();

            linksHeaderRow = addRow();
            personalReleasesRow = addRow();
            personalForkRow = addRow();
            forkChannelRow = -1;
            xChannelRow = -1;
            channelTipsRow = -1;
            // "Based on Nagram XF"
            sourceCodeRow = addRow();
        } else {
            donateInfoRow = addRow();
            personalInfoShadowRow = -1;

            linksHeaderRow = addRow();
            personalReleasesRow = -1;
            personalForkRow = -1;
            forkChannelRow = addRow();
            xChannelRow = addRow();
            channelTipsRow = addRow();
            sourceCodeRow = addRow();
        }
        datacenterStatusRow = addRow();
        linksShadowRow = addRow();
    }

    @Override
    protected String getActionBarTitle() {
        return getString(R.string.About);
    }

    private String getUpdateChannelDetail() {
        if (GitHubReleaseUpdater.isEnabled()) {
            return GitHubReleaseUpdater.getAutoCheckSummary();
        }
        switch (NaConfig.INSTANCE.getAutoUpdateChannel().Int()) {
            case UpdateHelper.UPDATE_OFF:
                return getString(R.string.AutoCheckUpdateOFF);
            case UpdateHelper.UPDATE_CHANNEL_RELEASE:
                return getString(R.string.AutoCheckUpdateRelease);
            case UpdateHelper.UPDATE_CHANNEL_BETA:
                return getString(R.string.AutoCheckUpdateBeta);
            default:
                return getString(R.string.AutoCheckUpdateOFF);
        }
    }

    private static String getPersonalReleasesUrl() {
        return "https://github.com/" + BuildConfig.GITHUB_UPDATE_REPO + "/releases";
    }

    private static String getPersonalVersion() {
        return "Nagram XF Personal " + (BuildConfig.GITHUB_RELEASE_TAG.isEmpty() ? BuildConfig.VERSION_NAME : BuildConfig.GITHUB_RELEASE_TAG);
    }

    private String getSimpleVersion() {
        String versionName = BuildConfig.VERSION_NAME.split("-")[0];
        return "Nagram XF v" + versionName;
    }

    private void openDonatePage() {
        android.app.Activity parent = getParentActivity();
        if (parent == null) return;
        Browser.openUrl(parent, "https://nagramxf.com/donate");
    }

    @Override
    protected void onItemClick(View view, int position, float x, float y) {
        if (position == versionRow) {
            Browser.openUrl(getParentActivity(), GitHubReleaseUpdater.isEnabled() ? getPersonalReleasesUrl() : "https://github.com/Keeperorowner/NagramXF#readme");
        } else if (position == updatesRow) {
            showUpdatesDialog();
        } else if (position == toggleLogsRow) {
            boolean wasLogsEnabled = BuildVars.LOGS_ENABLED;
            AndroidUtil.toggleLogs();
            listAdapter.notifyItemChanged(toggleLogsRow);
            if (!wasLogsEnabled && BuildVars.LOGS_ENABLED) {
                sendLogsRow = toggleLogsRow + 1;
                clearLogsRow = toggleLogsRow + 2;
                listAdapter.notifyItemInserted(sendLogsRow);
                listAdapter.notifyItemInserted(clearLogsRow);
                shiftRowsAfterLogsEnabled();
            } else if (wasLogsEnabled && !BuildVars.LOGS_ENABLED) {
                listAdapter.notifyItemRemoved(toggleLogsRow + 1);
                listAdapter.notifyItemRemoved(toggleLogsRow + 1);
                sendLogsRow = -1;
                clearLogsRow = -1;
                shiftRowsAfterLogsDisabled();
            }
        } else if (position == sendLogsRow) {
            ProfileActivity.sendLogs(getParentActivity(), false);
        } else if (position == clearLogsRow) {
            FileLog.cleanupLogs();
        } else if (position == forkChannelRow) {
            MessagesController.getInstance(currentAccount).openByUserName("NagramXF", NekoAboutActivity.this, 1);
        } else if (position == xChannelRow) {
            MessagesController.getInstance(currentAccount).openByUserName("NagramX", NekoAboutActivity.this, 1);
        } else if (position == channelTipsRow) {
            Browser.openUrl(getParentActivity(), "https://t.me/Nagram_XF_Chat");
        } else if (position == personalReleasesRow) {
            Browser.openUrl(getParentActivity(), getPersonalReleasesUrl());
        } else if (position == personalForkRow) {
            Browser.openUrl(getParentActivity(), PERSONAL_FORK_URL);
        } else if (position == sourceCodeRow) {
            Browser.openUrl(getParentActivity(), UPSTREAM_URL);
        } else if (position == datacenterStatusRow) {
            presentFragment(new DatacenterActivity(0));
        }
    }

    private void shiftRowsAfterLogsEnabled() {
        shiftRowsAfterLogs(2);
    }

    private void shiftRowsAfterLogsDisabled() {
        shiftRowsAfterLogs(-2);
    }

    private void shiftRowsAfterLogs(int delta) {
        donateInfoRow = shiftRow(donateInfoRow, delta);
        personalInfoShadowRow = shiftRow(personalInfoShadowRow, delta);
        linksHeaderRow = shiftRow(linksHeaderRow, delta);
        personalReleasesRow = shiftRow(personalReleasesRow, delta);
        personalForkRow = shiftRow(personalForkRow, delta);
        forkChannelRow = shiftRow(forkChannelRow, delta);
        xChannelRow = shiftRow(xChannelRow, delta);
        channelTipsRow = shiftRow(channelTipsRow, delta);
        sourceCodeRow = shiftRow(sourceCodeRow, delta);
        datacenterStatusRow = shiftRow(datacenterStatusRow, delta);
        linksShadowRow = shiftRow(linksShadowRow, delta);
        rowCount += delta;
    }

    private static int shiftRow(int row, int delta) {
        return row < 0 ? row : row + delta;
    }

    private void showUpdatesDialog() {
        BottomBuilder builder = new BottomBuilder(getParentActivity());
        builder.addTitle(getString(R.string.CheckUpdate));
        builder.addItem(getString(R.string.CheckUpdate), R.drawable.msg_retry, (it) -> {
            Browser.openUrl(getParentActivity(), "tg://update");
            return Unit.INSTANCE;
        });
        if (GitHubReleaseUpdater.isEnabled()) {
            builder.addItem(GitHubReleaseUpdater.getAutoCheckToggleLabel(), R.drawable.msg_channel, (it) -> {
                GitHubReleaseUpdater.setAutoCheckEnabled(!GitHubReleaseUpdater.isAutoCheckEnabled());
                if (listAdapter != null) {
                    listAdapter.notifyItemChanged(updatesRow);
                }
                return Unit.INSTANCE;
            });
            builder.show();
            return;
        }
        builder.addItem(getString(R.string.AutoCheckUpdateSwitch) + " - " + getUpdateChannelDetail(), R.drawable.msg_channel, (it) -> {
            showUpdateChannelDialog();
            return Unit.INSTANCE;
        });
        builder.show();
    }

    private void showUpdateChannelDialog() {
        BottomBuilder switchBuilder = new BottomBuilder(getParentActivity());
        switchBuilder.addTitle(getString(R.string.AutoCheckUpdateSwitch));
        switchBuilder.addRadioItem(getString(R.string.AutoCheckUpdateOFF), NaConfig.INSTANCE.getAutoUpdateChannel().Int() == UpdateHelper.UPDATE_OFF, (radioButtonCell) -> {
            NaConfig.INSTANCE.getAutoUpdateChannel().setConfigInt(UpdateHelper.UPDATE_OFF);
            switchBuilder.doRadioCheck(radioButtonCell);
            AndroidUtilities.runOnUIThread(() -> {
                switchBuilder.dismiss();
                UpdateHelper.cleanAppUpdate();
                if (listAdapter != null) {
                    listAdapter.notifyItemChanged(updatesRow);
                }
            }, 500);
            return Unit.INSTANCE;
        });
        switchBuilder.addRadioItem(getString(R.string.AutoCheckUpdateRelease), NaConfig.INSTANCE.getAutoUpdateChannel().Int() == UpdateHelper.UPDATE_CHANNEL_RELEASE, (radioButtonCell) -> {
            NaConfig.INSTANCE.getAutoUpdateChannel().setConfigInt(UpdateHelper.UPDATE_CHANNEL_RELEASE);
            switchBuilder.doRadioCheck(radioButtonCell);
            AndroidUtilities.runOnUIThread(() -> {
                switchBuilder.dismiss();
                Browser.openUrl(getParentActivity(), "tg://update");
                if (listAdapter != null) {
                    listAdapter.notifyItemChanged(updatesRow);
                }
            }, 500);
            return Unit.INSTANCE;
        });
        switchBuilder.addRadioItem(getString(R.string.AutoCheckUpdateBeta), NaConfig.INSTANCE.getAutoUpdateChannel().Int() == UpdateHelper.UPDATE_CHANNEL_BETA, (radioButtonCell) -> {
            NaConfig.INSTANCE.getAutoUpdateChannel().setConfigInt(UpdateHelper.UPDATE_CHANNEL_BETA);
            switchBuilder.doRadioCheck(radioButtonCell);
            AndroidUtilities.runOnUIThread(() -> {
                switchBuilder.dismiss();
                Browser.openUrl(getParentActivity(), "tg://update");
                if (listAdapter != null) {
                    listAdapter.notifyItemChanged(updatesRow);
                }
            }, 500);
            return Unit.INSTANCE;
        });
        showDialog(switchBuilder.create());
    }

    @Override
    protected BaseListAdapter createAdapter(Context context) {
        return new ListAdapter(context);
    }

    private class ListAdapter extends BaseListAdapter {

        public ListAdapter(Context context) {
            super(context);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, boolean partial) {
            switch (holder.getItemViewType()) {
                case TYPE_HEADER:
                    HeaderCell headerCell = (HeaderCell) holder.itemView;
                    if (position == infoHeaderRow) {
                        headerCell.setText(getString(R.string.NaxAboutInfo));
                    } else if (position == linksHeaderRow) {
                        headerCell.setText(getString(R.string.NaxLinks));
                    }
                    break;
                case TYPE_DETAIL_SETTINGS:
                    TextDetailSettingsCell detailCell = (TextDetailSettingsCell) holder.itemView;
                    if (position == versionRow) {
                        detailCell.setMultilineDetail(true);
                        if (GitHubReleaseUpdater.isEnabled()) {
                            detailCell.setTextAndValue(getPersonalVersion(), getString(R.string.PersonalAboutDesc), false);
                        } else {
                            detailCell.setTextAndValue(getSimpleVersion(), getString(R.string.NaxAboutDesc), false);
                        }
                    }
                    break;
                case TYPE_TEXT:
                    TextCell textCell = (TextCell) holder.itemView;
                    if (position == updatesRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.CheckUpdate), getUpdateChannelDetail(), R.drawable.msg_retry, true);
                    } else if (position == toggleLogsRow) {
                        textCell.setTextAndIcon(BuildVars.LOGS_ENABLED ? getString(R.string.DebugMenuDisableLogs) : getString(R.string.DebugMenuEnableLogs), R.drawable.bug, sendLogsRow != -1);
                    } else if (position == sendLogsRow) {
                        textCell.setTextAndIcon(getString(R.string.DebugSendLogs), R.drawable.ic_upward, true);
                    } else if (position == clearLogsRow) {
                        textCell.setTextAndIcon(getString(R.string.DebugClearLogs), R.drawable.msg_clear, false);
                    } else if (position == forkChannelRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.NagramXForkChannel), "@NagramXF", R.drawable.msg_channel, true);
                    } else if (position == xChannelRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.XChannel), "@NagramX", R.drawable.msg_channel, true);
                    } else if (position == channelTipsRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.OfficialGroupChat), "@NagramXF_Chat", R.drawable.msg_viewchats, true);
                    } else if (position == personalReleasesRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.PersonalAboutReleases), "GitHub", R.drawable.github_logo_white, true);
                    } else if (position == personalForkRow) {
                        textCell.setTextAndValueAndIcon(getString(R.string.PersonalAboutFork), "GitHub", R.drawable.github_logo_white, true);
                    } else if (position == sourceCodeRow) {
                        if (GitHubReleaseUpdater.isEnabled()) {
                            textCell.setTextAndValueAndIcon(getString(R.string.PersonalAboutBasedOn), "Nagram XF", R.drawable.msg_link, true);
                        } else {
                            textCell.setTextAndValueAndIcon(getString(R.string.SourceCode), "GitHub", R.drawable.github_logo_white, true);
                        }
                    } else if (position == datacenterStatusRow) {
                        textCell.setTextAndIcon(getString(R.string.DatacenterStatus), R.drawable.msg_info, false);
                    }
                    break;
                case TYPE_INFO_PRIVACY:
                    TextInfoPrivacyCell infoCell = (TextInfoPrivacyCell) holder.itemView;
                    if (position == donateInfoRow) {
                        infoCell.setBackground(new ColorDrawable(0x00000000));
                        infoCell.setText(AndroidUtilities.replaceSingleTag(getString(R.string.DonateInfo), Theme.key_windowBackgroundWhiteLinkText, 0, NekoAboutActivity.this::openDonatePage, resourceProvider));
                    }
                    break;
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == infoHeaderRow || position == linksHeaderRow) {
                return TYPE_HEADER;
            } else if (position == versionRow) {
                return TYPE_DETAIL_SETTINGS;
            } else if (position == linksShadowRow || position == personalInfoShadowRow) {
                return TYPE_SHADOW;
            } else if (position == donateInfoRow) {
                return TYPE_INFO_PRIVACY;
            } else {
                return TYPE_TEXT;
            }
        }
    }
}
