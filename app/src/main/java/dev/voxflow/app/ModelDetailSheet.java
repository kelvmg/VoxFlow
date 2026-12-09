package dev.voxflow.app;

import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

/**
 * Material 3 bottom sheet with speech model metadata, SHA-256 verification status and primary action.
 */
public class ModelDetailSheet extends BottomSheetDialogFragment {

    static final String TAG = "model_detail_sheet";
    private static final String ARG_ENTRY_ID = "entry_id";

    public ModelDetailSheet() {
        super(R.layout.model_detail);
    }

    static ModelDetailSheet create(String entryId) {
        Bundle args = new Bundle();
        args.putString(ARG_ENTRY_ID, entryId);
        ModelDetailSheet sheet = new ModelDetailSheet();
        sheet.setArguments(args);
        return sheet;
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        view.findViewById(R.id.detail_close).setOnClickListener(v -> dismiss());
        bind(view);
    }

    void refreshIfAttached() {
        View view = getView();
        if (view != null && isAdded()) {
            bind(view);
        }
    }

    private void bind(View view) {
        if (!(getActivity() instanceof ModelsActivity)) {
            dismissAllowingStateLoss();
            return;
        }
        ModelsActivity host = (ModelsActivity) getActivity();
        String entryId = requireArguments().getString(ARG_ENTRY_ID, "");
        ModelCatalog.Entry entry = host.findCatalogEntry(entryId);
        if (entry == null) {
            dismissAllowingStateLoss();
            return;
        }
        boolean installed = ModelStore.isInstalled(host, entry);
        if (!installed && !entry.offerDownload) {
            dismissAllowingStateLoss();
            return;
        }

        ((TextView) view.findViewById(R.id.detail_name)).setText(entry.name);
        ((TextView) view.findViewById(R.id.detail_meta)).setText(host.entryMetadata(entry));
        ((TextView) view.findViewById(R.id.detail_mode)).setText(entry.isStreaming()
                ? R.string.model_detail_streaming : R.string.model_detail_ordinary);

        boolean unverified = installed && !entry.isStreaming()
                && !ModelStore.isVerified(host, entry.file, entry.sha256);
        boolean verified = !unverified && (installed || !entry.sha256.isEmpty() || entry.isBundle());
        view.findViewById(R.id.detail_checksum).setVisibility(unverified ? View.VISIBLE : View.GONE);
        view.findViewById(R.id.detail_verified_badge).setVisibility(verified ? View.VISIBLE : View.GONE);

        Button license = view.findViewById(R.id.detail_license);
        license.setText(getString(R.string.model_detail_license, entry.license));
        license.setEnabled(!entry.licenseUrl.isEmpty());
        license.setOnClickListener(v -> host.openInBrowser(entry.licenseUrl));
        view.findViewById(R.id.detail_source).setOnClickListener(v -> host.openInBrowser(entry.source));

        boolean selected = installed && host.isEntrySelected(entry);
        boolean inProgress = host.isEntryDownloading(entry);
        Button action = view.findViewById(R.id.detail_action);
        action.setText(selected ? R.string.models_catalog_active : installed ? R.string.models_catalog_use
                : inProgress ? R.string.models_catalog_cancel : R.string.models_catalog_download);
        action.setEnabled(!selected);
        action.setOnClickListener(v -> {
            if (installed || inProgress || !host.isAnyDownloadRunning()) {
                dismiss();
            }
            host.onDetailActionClicked(entry, installed, inProgress);
        });
    }
}
