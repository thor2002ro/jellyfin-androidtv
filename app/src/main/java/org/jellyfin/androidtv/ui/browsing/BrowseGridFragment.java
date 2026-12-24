package org.jellyfin.androidtv.ui.browsing;

import static org.koin.java.KoinJavaComponent.inject;
import static org.jellyfin.androidtv.ui.presentation.CardPresenterKt.resolveBrowseGridSpacing;
import static org.jellyfin.androidtv.ui.presentation.CardPresenterKt.shouldShowBrowseCardInfo;
import static org.jellyfin.androidtv.ui.presentation.ComposeBrowseListPresenterKt.BROWSE_LIST_THUMBNAIL_HEIGHT_DP;
import static org.jellyfin.androidtv.ui.presentation.ComposeBrowseListPresenterKt.resolveBrowseImageRequestSize;

import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.RelativeLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.leanback.widget.OnItemViewClickedListener;
import androidx.leanback.widget.OnItemViewSelectedListener;
import androidx.leanback.widget.Presenter;
import androidx.leanback.widget.Row;
import androidx.leanback.widget.RowPresenter;
import androidx.lifecycle.Lifecycle;

import coil3.ImageLoader;
import coil3.request.ImageRequest;
import coil3.request.Disposable;

import org.jellyfin.androidtv.R;
import org.jellyfin.androidtv.constant.ChangeTriggerType;
import org.jellyfin.androidtv.constant.CustomMessage;
import org.jellyfin.androidtv.constant.Extras;
import org.jellyfin.androidtv.constant.GridDirection;
import org.jellyfin.androidtv.constant.ImageType;
import org.jellyfin.androidtv.constant.LibraryCardSpacing;
import org.jellyfin.androidtv.constant.LibraryViewStyle;
import org.jellyfin.androidtv.constant.PosterSize;
import org.jellyfin.androidtv.constant.QueryType;
import org.jellyfin.androidtv.data.model.FilterOptions;
import org.jellyfin.androidtv.data.model.DataRefreshService;
import org.jellyfin.androidtv.data.querying.GetUserViewsRequest;
import org.jellyfin.androidtv.data.repository.CustomMessageRepository;
import org.jellyfin.androidtv.data.service.BackgroundService;
import org.jellyfin.androidtv.databinding.HorizontalGridBrowseBinding;
import org.jellyfin.androidtv.preference.LibraryPreferences;
import org.jellyfin.androidtv.preference.PreferencesRepository;
import org.jellyfin.androidtv.ui.AlphaPickerView;
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem;
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncher;
import org.jellyfin.androidtv.ui.itemhandling.ItemRowAdapter;
import org.jellyfin.androidtv.ui.itemhandling.ItemRowAdapterHelperKt;
import org.jellyfin.androidtv.ui.presentation.BrowseCardGridPresenter;
import org.jellyfin.androidtv.ui.presentation.BrowseHeaderLayoutKt;
import org.jellyfin.androidtv.ui.presentation.CardPresenter;
import org.jellyfin.androidtv.ui.presentation.BrowseImageRequestSize;
import org.jellyfin.androidtv.ui.presentation.ComposeBrowseListPresenter;
import org.jellyfin.androidtv.ui.presentation.ComposeVerticalGridPresenter;
import org.jellyfin.androidtv.ui.presentation.HorizontalGridPresenter;
import org.jellyfin.androidtv.ui.presentation.KaleidescapeStylePresenter;
import org.jellyfin.androidtv.ui.itemhandling.BaseItemDtoBaseRowItem;
import org.jellyfin.androidtv.ui.navigation.Destinations;
import org.jellyfin.androidtv.ui.navigation.NavigationRepository;
import org.jellyfin.androidtv.util.CoroutineUtils;
import org.jellyfin.androidtv.util.ImageHelper;
import org.jellyfin.androidtv.util.InfoLayoutHelper;
import org.jellyfin.androidtv.util.KeyProcessor;
import org.jellyfin.androidtv.util.Utils;
import org.jellyfin.androidtv.util.apiclient.EmptyResponse;
import org.jellyfin.androidtv.util.apiclient.JellyfinImage;
import org.jellyfin.androidtv.util.apiclient.JellyfinImageKt;
import org.jellyfin.sdk.api.client.ApiClient;
import org.jellyfin.sdk.model.api.BaseItemDto;
import org.jellyfin.sdk.model.api.BaseItemKind;
import org.jellyfin.sdk.model.api.CollectionType;
import org.jellyfin.sdk.model.api.ItemSortBy;
import org.jellyfin.sdk.model.api.SortOrder;

import java.text.MessageFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import kotlin.Lazy;
import kotlin.Unit;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.serialization.json.Json;
import timber.log.Timber;

public class BrowseGridFragment extends Fragment implements View.OnKeyListener {
    private final static int CHUNK_SIZE_MINIMUM = 80;

    private String mainTitle;
    private FilterOptions mTemporaryFilters;
    private LibraryFilterChoices mFilterChoices = new LibraryFilterChoices();
    private FragmentActivity mActivity;
    private BaseRowItem mCurrentItem;
    private CompositeClickedListener mClickedListener = new CompositeClickedListener();
    private CompositeSelectedListener mSelectedListener = new CompositeSelectedListener();
    private final Handler mHandler = new Handler();
    private int mCardHeight;
    private BrowseRowDef mRowDef;
    private CardPresenter mCardPresenter;

    private boolean justLoaded = true;
    private PosterSize mPosterSizeSetting = PosterSize.MED;
    private ImageType mImageType = ImageType.POSTER;
    private GridDirection mGridDirection = GridDirection.HORIZONTAL;
    private LibraryCardSpacing mCardSpacing = LibraryCardSpacing.NORMAL;
    private LibraryViewStyle mViewStyle = LibraryViewStyle.CARDS;
    private boolean mShowCardTitles = false;
    private boolean determiningPosterSize = false;

    private UUID mParentId;
    private BaseItemDto mFolder;
    private LibraryPreferences libraryPreferences;

    private HorizontalGridBrowseBinding binding;
    private ItemRowAdapter mAdapter;
    private AlphabetPickerController mAlphabetPickerController;
    private Presenter mGridPresenter;
    private Presenter.ViewHolder mGridViewHolder;
    private View mGridView;
    private int mSelectedPosition = -1;
    private int mGridHeight = -1;
    private int mGridWidth = -1;
    private int mGridItemSpacingHorizontal = 0;
    private int mGridItemSpacingVertical = 0;
    private int mGridPaddingLeft = 0;
    private int mGridPaddingTop = 0;
    private int mGridHeaderHeight = 0;

    private final Lazy<BackgroundService> backgroundService = inject(BackgroundService.class);
    private final Lazy<PreferencesRepository> preferencesRepository = inject(PreferencesRepository.class);
    private final Lazy<CustomMessageRepository> customMessageRepository = inject(CustomMessageRepository.class);
    private final Lazy<ItemLauncher> itemLauncher = inject(ItemLauncher.class);
    private final Lazy<KeyProcessor> keyProcessor = inject(KeyProcessor.class);
    private final Lazy<ApiClient> api = inject(ApiClient.class);
    private final Lazy<DataRefreshService> dataRefreshService = inject(DataRefreshService.class);
    private final Lazy<NavigationRepository> navigationRepository = inject(NavigationRepository.class);
    private final Lazy<ImageLoader> imageLoader = inject(ImageLoader.class);

    private int mCardsScreenEst = 0;
    private int mCardsScreenStride = 0;
    private double mCardFocusScale = 1.05; // 105%, just a default we use the resource card_scale_focus otherwise
    private final int MIN_NUM_CARDS = 5; // minimum number of visible cards we allow, this results in more empty space
    private final double CARD_SPACING_PCT = 1.0; // 100% expressed as relative to the padding_left/top, which depends on the mCardFocusScale and AspectRatio
    private final double CARD_SPACING_HORIZONTAL_BANNER_PCT = 0.5; // 50% allow horizontal card overlapping for banners, otherwise spacing is too large
    private final int VIEW_SELECT_UPDATE_DELAY = 250; // delay in ms until we update the top-row info for a selected item
    private final int BACKGROUND_UPDATE_DELAY = 1500;
    private final int SELECTION_RESTORE_WINDOW_MS = 1500;
    private static final int BROWSE_CARD_TITLE_HEIGHT_DP = 26;
    private static final int OVERLAY_FOCUS_NONE = 0;
    private static final int OVERLAY_FOCUS_FILTERS = 1;
    private static final int OVERLAY_FOCUS_SETTINGS = 2;

    private boolean mDirty = true; // CardHeight, RowDef or GridSize changed
    private boolean mPreferencesLoaded = false;
    private boolean mQueryChangePending = false;
    private int mOverlayFocusTarget = OVERLAY_FOCUS_NONE;
    private boolean mViewInitialized = false;
    private int mLastImagePrefetchPosition = -1;
    private int mLastImagePrefetchItemsLoaded = -1;
    private int mPendingSelectedPosition = -1;
    private boolean mRestoringSelectedPosition = false;
    private int mSelectionRestoreGeneration = 0;
    private final Map<String, Disposable> mImagePrefetches = new HashMap<>();

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // init with some working defaults
        DisplayMetrics display = requireContext().getResources().getDisplayMetrics();
        // top + bottom in dp, elements scale with density so adjust accordingly
        mGridHeight = Math.round(display.heightPixels / getResources().getDisplayMetrics().density - 130.6f);
        mGridWidth = Math.round(display.widthPixels / getResources().getDisplayMetrics().density);


        mActivity = getActivity();

        mFolder = Json.Default.decodeFromString(BaseItemDto.Companion.serializer(), getArguments().getString(Extras.Folder));
        mParentId = mFolder.getId();
        mainTitle = mFolder.getName();
        String presetFilters = getArguments().getString(Extras.Filters);
        if (presetFilters != null) {
            mTemporaryFilters = FilterOptions.decode(savedInstanceState != null
                    ? savedInstanceState.getString(Extras.Filters, presetFilters) : presetFilters);
        }
        mCardFocusScale = getResources().getFraction(R.fraction.card_scale_focus, 1, 1);

        sortOptions = new HashMap<>();
        {
            boolean isTvShows = mFolder.getCollectionType() == CollectionType.TVSHOWS;

            sortOptions.put(0, new SortOption(getString(R.string.lbl_name), ItemSortBy.SORT_NAME, SortOrder.ASCENDING));
            if (isTvShows) {
                sortOptions.put(1, new SortOption(getString(R.string.lbl_date_show_added), ItemSortBy.DATE_CREATED, SortOrder.DESCENDING));
            } else {
                sortOptions.put(1, new SortOption(getString(R.string.lbl_date_added), ItemSortBy.DATE_CREATED, SortOrder.DESCENDING));
            }
            sortOptions.put(2, new SortOption(getString(R.string.lbl_premier_date), ItemSortBy.PREMIERE_DATE, SortOrder.DESCENDING));
            sortOptions.put(3, new SortOption(getString(R.string.lbl_rating), ItemSortBy.OFFICIAL_RATING, SortOrder.ASCENDING));
            sortOptions.put(4, new SortOption(getString(R.string.lbl_community_rating), ItemSortBy.COMMUNITY_RATING, SortOrder.DESCENDING));
            sortOptions.put(5, new SortOption(getString(R.string.lbl_critic_rating), ItemSortBy.CRITIC_RATING, SortOrder.DESCENDING));

            if (isTvShows) {
                sortOptions.put(6, new SortOption(getString(R.string.lbl_last_played), ItemSortBy.SERIES_DATE_PLAYED, SortOrder.DESCENDING));
                sortOptions.put(7, new SortOption(getString(R.string.lbl_date_episode_added), ItemSortBy.DATE_LAST_CONTENT_ADDED, SortOrder.DESCENDING));
            } else {
                sortOptions.put(6, new SortOption(getString(R.string.lbl_last_played), ItemSortBy.DATE_PLAYED, SortOrder.DESCENDING));
                if (mFolder.getCollectionType() == CollectionType.MOVIES) {
                    sortOptions.put(7, new SortOption(getString(R.string.lbl_runtime), ItemSortBy.RUNTIME, SortOrder.ASCENDING));
                }
            }
        }

        BrowseGridFragmentHelperKt.loadLibraryPreferences(this, preferencesRepository.getValue(), Objects.requireNonNull(mFolder.getDisplayPreferencesId()), preferences -> {
            initializeLibraryPreferences(preferences);
            return Unit.INSTANCE;
        });
    }

    private void initializeLibraryPreferences(LibraryPreferences preferences) {
        libraryPreferences = preferences;
        mPosterSizeSetting = libraryPreferences.get(LibraryPreferences.Companion.getPosterSize());
        mImageType = libraryPreferences.get(LibraryPreferences.Companion.getImageType());
        mGridDirection = libraryPreferences.get(LibraryPreferences.Companion.getGridDirection());
        mCardSpacing = libraryPreferences.get(LibraryPreferences.Companion.getCardSpacing());
        mViewStyle = libraryPreferences.get(LibraryPreferences.Companion.getViewStyle());
        mShowCardTitles = libraryPreferences.get(LibraryPreferences.Companion.getShowCardTitles());
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) {
            mImageType = ImageType.POSTER;
            mShowCardTitles = false;
        }

        setGridPresenter(createGridPresenter(mGridDirection, mViewStyle));

        setDefaultGridRowCols(mPosterSizeSetting, mImageType);
        setAutoCardGridValues();
        setupQueries();
        setupEventListeners();

        mPreferencesLoaded = true;
        initializeView();
    }

    static Presenter createGridPresenter(GridDirection direction) {
        return createGridPresenter(direction, LibraryViewStyle.CARDS);
    }

    static Presenter createGridPresenter(GridDirection direction, LibraryViewStyle viewStyle) {
        if (viewStyle == LibraryViewStyle.DENSE_LIST) return new ComposeBrowseListPresenter();
        if (viewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) return new KaleidescapeStylePresenter();
        return direction == GridDirection.VERTICAL
                ? new ComposeVerticalGridPresenter()
                : new HorizontalGridPresenter();
    }

    private GridDirection getNavigationControlsDirection() {
        return effectiveNavigationControlsDirection(mViewStyle, mGridDirection);
    }

    static GridDirection effectiveNavigationControlsDirection(LibraryViewStyle style, GridDirection cardDirection) {
        if (style == LibraryViewStyle.KALEIDESCAPE_STYLE) return GridDirection.HORIZONTAL;
        return style == LibraryViewStyle.DENSE_LIST ? GridDirection.VERTICAL : cardDirection;
    }

    static boolean shouldDrawBrowseBackground(LibraryViewStyle style, GridDirection direction) {
        return style == LibraryViewStyle.CARDS && direction == GridDirection.HORIZONTAL;
    }

    static int nextSelectionAfterQueryChange(int totalItems) {
        return totalItems > 0 ? 0 : -1;
    }

    static boolean shouldRetrieveGrid(boolean adapterRebuilt, boolean queryChangePending, int itemsLoaded) {
        return adapterRebuilt || queryChangePending || itemsLoaded <= 0;
    }

    static boolean shouldKeepToolbarFocusable(int itemsLoaded, boolean filtersActive) {
        return itemsLoaded == 0 && filtersActive;
    }

    static boolean shouldRemoveFilteredItem(FilterOptions filters, boolean favorite, boolean played) {
        return (filters.isFavoriteOnly() && !favorite) ||
                (filters.isUnwatchedOnly() && played) ||
                (filters.isWatchedOnly() && !played);
    }

    static boolean shouldApplyLibraryFilters(FilterOptions current, FilterOptions next) {
        return !Objects.equals(current, next);
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = HorizontalGridBrowseBinding.inflate(inflater, container, false);
        BrowseHeaderLayoutKt.configureBrowseBackground(binding.background, true);
        binding.counter.addOnLayoutChangeListener((counter, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            configureFooterRotation(counter, GridDirection.VERTICAL.equals(getNavigationControlsDirection()), Utils.convertDpToPixel(requireContext(), 8));
            updateVerticalStatusBounds();
        });
        binding.statusText.addOnLayoutChangeListener((status, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                configureFooterRotation(status, GridDirection.VERTICAL.equals(getNavigationControlsDirection()), 0));
        binding.getRoot().addOnLayoutChangeListener((root, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                updateVerticalStatusBounds());
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        if (mainTitle != null) binding.title.setText(mainTitle);
        initializeView();
    }

    private void initializeView() {
        if (!mPreferencesLoaded || binding == null || mViewInitialized) return;

        configureNavigationControls();
        createGrid();
        loadGrid();
        addTools();

        mViewInitialized = true;
    }

    private void configureNavigationControls() {
        GridDirection controlsDirection = getNavigationControlsDirection();
        boolean vertical = GridDirection.VERTICAL.equals(controlsDirection);
        BrowseHeaderLayoutKt.configureBrowseBackground(binding.background, shouldDrawBrowseBackground(mViewStyle, mGridDirection));
        ViewGroup.MarginLayoutParams counterParams = (ViewGroup.MarginLayoutParams) binding.counter.getLayoutParams();
        counterParams.bottomMargin = vertical ? Utils.convertDpToPixel(requireContext(), 24) : 0;
        binding.counter.setLayoutParams(counterParams);
        configureFooterRotation(binding.counter, vertical, Utils.convertDpToPixel(requireContext(), 8));
        configureFooterRotation(binding.statusText, vertical, 0);
        binding.toolBar.setVisibility(vertical ? View.GONE : View.VISIBLE);
        binding.verticalToolBar.setVisibility(vertical ? View.VISIBLE : View.GONE);
        binding.alphaPickerVertical.setVertical(true);
        binding.alphaPickerHorizontal.setVisibility(vertical ? View.GONE : View.VISIBLE);
        binding.alphaPickerVertical.setVisibility(vertical ? View.VISIBLE : View.GONE);
        mActiveToolBar = vertical ? binding.verticalToolBar : binding.toolBar;
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) {
            RelativeLayout.LayoutParams statusParams = (RelativeLayout.LayoutParams) binding.statusText.getLayoutParams();
            statusParams.removeRule(RelativeLayout.ALIGN_PARENT_END);
            statusParams.bottomMargin = 0;
            binding.statusText.setMaxWidth(Utils.convertDpToPixel(requireContext(), 360));
        }
        KaleidescapeStylePresenter.configureHost(binding, mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE);
        updateNavigationControlsSpacing();
        DisplayMetrics display = getResources().getDisplayMetrics();
        ViewGroup.MarginLayoutParams gridParams = (ViewGroup.MarginLayoutParams) binding.rowsFragment.getLayoutParams();
        int headerHeight = 0;
        if (mViewStyle != LibraryViewStyle.KALEIDESCAPE_STYLE) {
            binding.title.measure(View.MeasureSpec.makeMeasureSpec(display.widthPixels, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            ViewGroup.MarginLayoutParams titleParams = (ViewGroup.MarginLayoutParams) binding.title.getLayoutParams();
            ViewGroup.MarginLayoutParams infoParams = (ViewGroup.MarginLayoutParams) binding.infoRow.getLayoutParams();
            headerHeight = titleParams.topMargin + binding.title.getMeasuredHeight() +
                    binding.genres.getLayoutParams().height + infoParams.topMargin + infoParams.height;
        }
        mGridHeaderHeight = vertical ? pixelsToDp(headerHeight, display.density) + 6 : 0;
        mGridHeight = mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE ?
                Math.round(display.heightPixels / display.density - KaleidescapeStylePresenter.FOOTER_HEIGHT_DP) :
                pixelsToDp(display.heightPixels - headerHeight - Utils.convertDpToPixel(requireContext(), 6) - gridParams.bottomMargin, display.density);
        setAutoCardGridValues();

        AlphaPickerView picker = vertical ? binding.alphaPickerVertical : binding.alphaPickerHorizontal;
        picker.setOnAlphaSelected(letter -> {
            prepareForQueryChange();
            mAdapter.setStartLetter(letter.toString());
            loadGrid();
            return null;
        });
    }

    private void updateAlphabetPickerVisibility() {
        if (binding == null) return;
        binding.alphaPickerHorizontal.setVisibility(
                shouldShowAlphabetPicker(GridDirection.HORIZONTAL, getNavigationControlsDirection()) ? View.VISIBLE : View.GONE
        );
        binding.alphaPickerVertical.setVisibility(
                shouldShowAlphabetPicker(GridDirection.VERTICAL, getNavigationControlsDirection()) ? View.VISIBLE : View.GONE
        );
        updateNavigationControlsSpacing();
        if (mAdapter != null) {
            if (mAlphabetPickerController == null) mAlphabetPickerController = new AlphabetPickerController(api.getValue(), dataRefreshService.getValue());
            mAlphabetPickerController.update(getViewLifecycleOwner(), mAdapter, "#" + getString(R.string.byletter_letters),
                    binding.alphaPickerHorizontal, binding.alphaPickerVertical);
        }
    }

    private void updateNavigationControlsSpacing() {
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) return;
        GridDirection controlsDirection = getNavigationControlsDirection();
        ViewGroup.MarginLayoutParams titleParams = (ViewGroup.MarginLayoutParams) binding.title.getLayoutParams();
        titleParams.setMarginStart(GridDirection.HORIZONTAL.equals(controlsDirection) ?
                Utils.convertDpToPixel(requireContext(), 12) : Math.round(50 * getResources().getDisplayMetrics().scaledDensity));
        titleParams.topMargin = Utils.convertDpToPixel(requireContext(), GridDirection.HORIZONTAL.equals(controlsDirection) ? 4 : 8);
        binding.title.setLayoutParams(titleParams);
        int headerPaddingStart = GridDirection.HORIZONTAL.equals(controlsDirection) ? Utils.convertDpToPixel(requireContext(), 8) : 0;
        for (View headerView : new View[]{binding.title, binding.genres, binding.infoRow}) {
            headerView.setPaddingRelative(headerPaddingStart, headerView.getPaddingTop(), headerView.getPaddingEnd(), headerView.getPaddingBottom());
        }
        ViewGroup.MarginLayoutParams infoParams = (ViewGroup.MarginLayoutParams) binding.infoRow.getLayoutParams();
        infoParams.topMargin = Utils.convertDpToPixel(requireContext(), GridDirection.HORIZONTAL.equals(controlsDirection) ? 4 : 2);
        binding.infoRow.setLayoutParams(infoParams);
        ViewGroup.MarginLayoutParams toolbarParams = (ViewGroup.MarginLayoutParams) binding.toolBar.getLayoutParams();
        toolbarParams.topMargin = Utils.convertDpToPixel(requireContext(), GridDirection.HORIZONTAL.equals(controlsDirection) ? 14 : 12);
        binding.toolBar.setLayoutParams(toolbarParams);
        ViewGroup.MarginLayoutParams verticalToolbarParams = (ViewGroup.MarginLayoutParams) binding.verticalToolBar.getLayoutParams();
        verticalToolbarParams.width = Utils.convertDpToPixel(requireContext(), 26);
        verticalToolbarParams.setMarginEnd(0);
        binding.verticalToolBar.setLayoutParams(verticalToolbarParams);
        ViewGroup.LayoutParams verticalAlphabetParams = binding.alphaPickerVertical.getLayoutParams();
        verticalAlphabetParams.width = Utils.convertDpToPixel(requireContext(), 18);
        binding.alphaPickerVertical.setLayoutParams(verticalAlphabetParams);
        ViewGroup.MarginLayoutParams counterParams = (ViewGroup.MarginLayoutParams) binding.counter.getLayoutParams();
        counterParams.setMarginEnd(Utils.convertDpToPixel(requireContext(), GridDirection.VERTICAL.equals(controlsDirection) ? 2 : 12));
        binding.counter.setLayoutParams(counterParams);
        ViewGroup.LayoutParams alphabetParams = binding.alphaPickerHorizontal.getLayoutParams();
        alphabetParams.height = Utils.convertDpToPixel(requireContext(), 18);
        binding.alphaPickerHorizontal.setLayoutParams(alphabetParams);
        RelativeLayout.LayoutParams statusParams = (RelativeLayout.LayoutParams) binding.statusText.getLayoutParams();
        if (GridDirection.HORIZONTAL.equals(controlsDirection)) {
            statusParams.removeRule(RelativeLayout.ALIGN_BASELINE);
            statusParams.removeRule(RelativeLayout.ALIGN_PARENT_END);
            statusParams.addRule(RelativeLayout.ALIGN_START, binding.title.getId());
            statusParams.addRule(RelativeLayout.ABOVE, binding.alphaPickerHorizontal.getId());
            statusParams.setMarginEnd(0);
            statusParams.bottomMargin = 0;
            binding.statusText.setMaxWidth(Utils.convertDpToPixel(requireContext(), 360));
        } else {
            statusParams.removeRule(RelativeLayout.ALIGN_BASELINE);
            statusParams.removeRule(RelativeLayout.ALIGN_START);
            statusParams.addRule(RelativeLayout.ALIGN_PARENT_END);
            statusParams.addRule(RelativeLayout.ABOVE, binding.counter.getId());
            statusParams.setMarginEnd(Utils.convertDpToPixel(requireContext(), 2));
        }
        binding.statusText.setLayoutParams(statusParams);
        boolean vertical = GridDirection.VERTICAL.equals(controlsDirection);
        RelativeLayout.LayoutParams gridParams = (RelativeLayout.LayoutParams) binding.rowsFragment.getLayoutParams();
        gridParams.setMarginStart(0);
        gridParams.setMarginEnd(0);
        if (vertical) {
            gridParams.removeRule(RelativeLayout.BELOW);
            gridParams.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        } else {
            gridParams.removeRule(RelativeLayout.ALIGN_PARENT_TOP);
            gridParams.addRule(RelativeLayout.BELOW, binding.infoRow.getId());
        }
        gridParams.topMargin = Utils.convertDpToPixel(requireContext(), vertical ? 0 : 6);
        gridParams.bottomMargin = Utils.convertDpToPixel(requireContext(), getGridHostBottomMarginDp(controlsDirection));
        binding.rowsFragment.setLayoutParams(gridParams);
    }

    private void updateVerticalStatusBounds() {
        if (binding == null || !GridDirection.VERTICAL.equals(getNavigationControlsDirection())) return;
        RelativeLayout.LayoutParams params = (RelativeLayout.LayoutParams) binding.statusText.getLayoutParams();
        int gap = Utils.convertDpToPixel(requireContext(), 8);
        int bottomMargin = Math.max(0, binding.counter.getWidth() - binding.counter.getHeight()) + gap;
        if (params.bottomMargin != bottomMargin) {
            params.bottomMargin = bottomMargin;
            binding.statusText.setLayoutParams(params);
        }
        int width = getVerticalStatusWidth(binding.verticalToolBar.getBottom(), binding.counter.getBottom(), binding.counter.getWidth(), gap);
        if (binding.statusText.getMaxWidth() != width) binding.statusText.setMaxWidth(width);
    }

    static int getVerticalStatusWidth(int toolbarBottom, int counterBottom, int counterWidth, int gap) {
        return Math.max(0, counterBottom - counterWidth - toolbarBottom - gap * 2);
    }

    static void configureFooterRotation(View counter, boolean vertical, int rise) {
        counter.setRotation(vertical ? 90f : 0f);
        counter.setPivotX(counter.getWidth());
        counter.setPivotY(0f);
        counter.setTranslationY(vertical ? counter.getHeight() - rise : 0f);
    }
	static int getGridHostSideMarginDp(GridDirection direction) {
		return GridDirection.VERTICAL.equals(direction) ? 20 : 0;
	}

	static int getGridHostEndMarginDp(GridDirection direction) {
		return GridDirection.VERTICAL.equals(direction) ? 26 : 0;
	}

	static int getGridHostBottomMarginDp(GridDirection direction) {
		return GridDirection.VERTICAL.equals(direction) ? 0 : 32;
	}

    static int pixelsToDp(int pixels, float density) {
        return Math.round(pixels / density);
    }

    static int getHorizontalBrowseCardHeight(int rowHeight, boolean showCardTitles) {
        return Math.max(rowHeight - (showCardTitles ? BROWSE_CARD_TITLE_HEIGHT_DP : 0), 1);
    }

    static boolean shouldShowAlphabetPicker(GridDirection pickerDirection, GridDirection gridDirection) {
        return pickerDirection.equals(gridDirection);
    }

    @Override
    public boolean onKey(View v, int keyCode, KeyEvent event) {
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE && keyCode == KeyEvent.KEYCODE_DPAD_UP) return false;
        if (shouldMoveFocusFromGridToHome(getNavigationControlsDirection(), event.getAction(), keyCode)) {
            return binding != null && binding.clock.getHomeButton().requestFocus();
        }
        if (shouldMoveFocusFromGridToToolbar(getNavigationControlsDirection(), event.getAction(), keyCode)) {
            return focusFirstToolbarAction();
        }
        if (event.getAction() != KeyEvent.ACTION_UP) return false;
        return keyProcessor.getValue().handleKey(keyCode, mCurrentItem, mActivity);
    }

    static boolean shouldMoveFocusFromGridToToolbar(GridDirection direction, int action, int keyCode) {
        return GridDirection.HORIZONTAL.equals(direction) &&
                action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_DPAD_UP;
    }

    static boolean shouldMoveFocusFromGridToHome(GridDirection direction, int action, int keyCode) {
        return GridDirection.VERTICAL.equals(direction) &&
                action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_DPAD_UP;
    }

    static boolean shouldConfigureNavigationControlsFocus(GridDirection direction) {
        return GridDirection.HORIZONTAL.equals(direction);
    }

    static boolean shouldMoveFocusFromToolbarToHome(GridDirection direction, int action, int keyCode) {
        return GridDirection.HORIZONTAL.equals(direction) &&
                action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_DPAD_UP;
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mTemporaryFilters != null) outState.putString(Extras.Filters, mTemporaryFilters.encode());
    }

    @Override
    public void onDestroyView() {
        cancelImagePrefetches();
        if (mAdapter != null) mAdapter.cancelRetrieval();
        if (mAlphabetPickerController != null) mAlphabetPickerController.cancel();
        releaseGrid();
        super.onDestroyView();

        unbindGrid();
        binding = null;
        mViewInitialized = false;
    }

    private void createGrid() {
        releaseGrid();
        mGridViewHolder = mGridPresenter.onCreateViewHolder(binding.rowsFragment);
        if (mGridViewHolder instanceof ComposeBrowseListPresenter.ViewHolder) {
            ComposeBrowseListPresenter presenter = (ComposeBrowseListPresenter) mGridPresenter;
            mGridView = ((ComposeBrowseListPresenter.ViewHolder) mGridViewHolder).getListView();
            presenter.configure(8 + getGridHostSideMarginDp(GridDirection.VERTICAL),
                    8 + getGridHostEndMarginDp(GridDirection.VERTICAL), 12,
                    resolveBrowseGridSpacing(6, mCardSpacing), mGridHeaderHeight);
        } else if (mGridPresenter instanceof BrowseCardGridPresenter) {
            BrowseCardGridPresenter presenter = (BrowseCardGridPresenter) mGridPresenter;
            boolean horizontal = presenter instanceof HorizontalGridPresenter;
            int paddingStart = mGridPaddingLeft;
            int paddingEnd = mGridPaddingLeft;
            if (!horizontal) {
                paddingStart += getGridHostSideMarginDp(GridDirection.VERTICAL);
                paddingEnd += getGridHostEndMarginDp(GridDirection.VERTICAL);
            }
            int verticalPadding = 16;
            mGridView = horizontal ? ((HorizontalGridPresenter.ViewHolder) mGridViewHolder).getGridView() : mGridViewHolder.view;
            if (horizontal) {
                ViewGroup.MarginLayoutParams titleMargin = (ViewGroup.MarginLayoutParams) binding.title.getLayoutParams();
                ViewGroup.MarginLayoutParams clockMargin = (ViewGroup.MarginLayoutParams) binding.clock.getLayoutParams();
                float density = getResources().getDisplayMetrics().density;
                paddingStart = pixelsToDp(titleMargin.getMarginStart(), density);
                paddingEnd = pixelsToDp(clockMargin.getMarginEnd(), density);
                verticalPadding = mGridPaddingTop;
            }
            if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) {
                paddingStart = 8;
                paddingEnd = 8;
            }
            presenter.configure(
                    mImageType,
                    mCardHeight,
                    presenter.getSpanCount(),
                    mGridItemSpacingHorizontal,
                    mGridItemSpacingVertical,
                    shouldShowBrowseCardInfo(mViewStyle, mShowCardTitles),
                    paddingStart,
                    paddingEnd,
                    verticalPadding,
                    mGridHeaderHeight
            );
        }
        if (mGridView.getId() == View.NO_ID) mGridView.setId(View.generateViewId());
        mGridView.setFocusable(true);
        mGridView.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) setGridSelectedPosition(Math.max(getGridSelectedPosition(), 0));
        });
        binding.rowsFragment.removeAllViews();
        binding.rowsFragment.addView(mGridViewHolder.view);

        updateAdapter();

        // Focus the grid by default
        mGridView.requestFocus();
    }

    private void cancelSelectionRestore() {
        if (!mRestoringSelectedPosition) return;

        mRestoringSelectedPosition = false;
        mSelectionRestoreGeneration++;
    }

    private int getGridSelectedPosition() {
        if (mGridPresenter instanceof BrowseCardGridPresenter) {
            return ((BrowseCardGridPresenter) mGridPresenter).getPosition();
        } else if (mGridPresenter instanceof ComposeBrowseListPresenter) {
            return ((ComposeBrowseListPresenter) mGridPresenter).getPosition();
        }
        return -1;
    }

    private void setGridSelectedPosition(int position) {
        if (mGridPresenter instanceof BrowseCardGridPresenter) {
            ((BrowseCardGridPresenter) mGridPresenter).setPosition(position);
        } else if (mGridPresenter instanceof ComposeBrowseListPresenter) {
            ((ComposeBrowseListPresenter) mGridPresenter).setPosition(position);
        }
    }

    private void keepGridFocused() {
        View grid = mGridView;
        if (grid == null || mAdapter == null || mAdapter.getItemsLoaded() <= 0) return;

        grid.post(() -> {
            if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED) || isHidden()) return;
            View focused = mActivity != null ? mActivity.getCurrentFocus() : null;
            if (isFocusInsideGrid(focused, grid)) return;
            grid.requestFocus();
        });
    }

    private boolean isFocusInsideGrid(View focused, View grid) {
        View view = focused;
        while (view != null) {
            if (view == grid) return true;
            ViewParent parent = view.getParent();
            view = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    private void applyPendingSelectedPosition() {
        if (mAdapter == null || mGridView == null || mAdapter.getItemsLoaded() <= 0) return;

        int position = getSafeSelectedPosition(
                mPendingSelectedPosition,
                mSelectedPosition,
                getGridSelectedPosition(),
                mAdapter.getItemsLoaded()
        );
        if (position < 0) return;

        mSelectedPosition = position;
        mPendingSelectedPosition = position;
        mRestoringSelectedPosition = true;
        int restoreGeneration = ++mSelectionRestoreGeneration;
        setGridSelectedPosition(position);
        mHandler.postDelayed(() -> {
            if (mSelectionRestoreGeneration == restoreGeneration) {
                mRestoringSelectedPosition = false;
            }
        }, SELECTION_RESTORE_WINDOW_MS);
    }

    static int getSafeSelectedPosition(int pendingSelectedPosition, int selectedPosition, int gridSelectedPosition, int itemsLoaded) {
        if (itemsLoaded <= 0) return -1;

        int position = pendingSelectedPosition >= 0
                ? pendingSelectedPosition
                : selectedPosition >= 0
                        ? selectedPosition
                        : Math.max(gridSelectedPosition, 0);

        return Math.min(position, itemsLoaded - 1);
    }

    private void prefetchCardImages(int position) {
        if (mAdapter == null || position < 0 || mAdapter.getItemsLoaded() <= 0) return;

        int itemsLoaded = mAdapter.getItemsLoaded();
        int stride = Math.max(1, mCardsScreenEst);
        if (mLastImagePrefetchPosition >= 0
                && mLastImagePrefetchItemsLoaded == itemsLoaded
                && Math.abs(position - mLastImagePrefetchPosition) < stride) return;
        mLastImagePrefetchPosition = position;
        mLastImagePrefetchItemsLoaded = itemsLoaded;

        ImageType prefetchImageType = mViewStyle == LibraryViewStyle.DENSE_LIST ? ImageType.THUMB : mImageType;
        BrowseImageRequestSize imageRequestSize = resolveBrowseImageRequestSize(
                mViewStyle,
                (int) getCardWidthBy(mCardHeight, prefetchImageType, mFolder),
                mCardHeight
        );
        int maxHeight = Utils.convertDpToPixel(requireContext(), imageRequestSize.getHeightDp());
        int maxWidth = Utils.convertDpToPixel(requireContext(), imageRequestSize.getWidthDp());
        int start = Math.min(itemsLoaded, position + 1 + Math.max(1, mCardsScreenEst));
        int end = Math.min(itemsLoaded, start + Math.max(1, mCardsScreenStride));
        Set<String> urls = new LinkedHashSet<>();
        for (int i = start; i < end; i++) {
            if (!(mAdapter.get(i) instanceof BaseRowItem)) continue;

            JellyfinImage image = ((BaseRowItem) mAdapter.get(i)).getImage(prefetchImageType);
            if (image == null) continue;

            String url = JellyfinImageKt.getUrl(image, api.getValue(), maxWidth, maxHeight, null, null);
            urls.add(url);
        }
        cancelObsoleteImagePrefetches(mImagePrefetches, urls);
        for (String url : urls) {
            if (mImagePrefetches.containsKey(url)) continue;
            mImagePrefetches.put(url, imageLoader.getValue().enqueue(new ImageRequest.Builder(requireContext()).data(url).build()));
        }
    }

    static void cancelObsoleteImagePrefetches(Map<String, Disposable> requests, Set<String> retainedUrls) {
        requests.entrySet().removeIf(entry -> {
            if (retainedUrls.contains(entry.getKey())) return false;
            entry.getValue().dispose();
            return true;
        });
    }

    private void cancelImagePrefetches() {
        cancelObsoleteImagePrefetches(mImagePrefetches, Collections.emptySet());
        mLastImagePrefetchPosition = -1;
        mLastImagePrefetchItemsLoaded = -1;
    }

    private void updateAdapter() {
        if (mGridView != null && mAdapter != null) {
            mGridPresenter.onBindViewHolder(mGridViewHolder, mAdapter);
            if (mSelectedPosition >= 0 && mAdapter.getItemsLoaded() > mSelectedPosition) {
                setGridSelectedPosition(mSelectedPosition);
            }
        }
    }

    /**
     * Sets the grid presenter.
     */
    private void setGridPresenter(Presenter gridPresenter) {
        if (gridPresenter == null) {
            throw new IllegalArgumentException("Grid presenter may not be null");
        }
        if (!(gridPresenter instanceof BrowseCardGridPresenter) &&
                !(gridPresenter instanceof ComposeBrowseListPresenter)) {
            throw new IllegalArgumentException("Unsupported grid presenter");
        }

        releaseGrid();
        if (gridPresenter instanceof ComposeBrowseListPresenter) {
            ComposeBrowseListPresenter presenter = (ComposeBrowseListPresenter) gridPresenter;
            presenter.setOnItemViewSelectedListener(mRowSelectedListener);
            presenter.setOnItemViewClickedListener(mClickedListener);
            presenter.setOnDirectionalKeyListener(this::cancelSelectionRestore);
            presenter.setOnKeyListener(this);
        } else if (gridPresenter instanceof BrowseCardGridPresenter) {
            BrowseCardGridPresenter presenter = (BrowseCardGridPresenter) gridPresenter;
            presenter.setOnItemViewSelectedListener(mRowSelectedListener);
            presenter.setOnItemViewClickedListener(mClickedListener);
            presenter.setOnDirectionalKeyListener(this::cancelSelectionRestore);
            presenter.setOnKeyListener(this);
        }
        mGridPresenter = gridPresenter;
    }

    private void configureNavigationControlsFocus() {
        if (mGridView == null || mActiveToolBar == null) return;

        boolean vertical = GridDirection.VERTICAL.equals(getNavigationControlsDirection());
        AlphaPickerView picker = vertical ? binding.alphaPickerVertical : binding.alphaPickerHorizontal;
        picker.setGridFocusTargetId(mGridView.getId());
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) {
            KaleidescapeStylePresenter.configureFooterFocus(binding, mGridView);
            return;
        }
        if (!shouldConfigureNavigationControlsFocus(getNavigationControlsDirection())) return;

        View homeButton = binding.clock.getHomeButton();
        View firstToolbarAction = mActiveToolBar.getChildAt(0);
        if (firstToolbarAction == null) return;

        for (int index = 0; index < mActiveToolBar.getChildCount(); index++) {
            View action = mActiveToolBar.getChildAt(index);
            if (action.getId() == View.NO_ID) action.setId(View.generateViewId());
            action.setOnKeyListener((view, keyCode, event) ->
                    shouldMoveFocusFromToolbarToHome(getNavigationControlsDirection(), event.getAction(), keyCode) &&
                            homeButton.requestFocus());
            action.setNextFocusDownId(mGridView.getId());
        }

        homeButton.setNextFocusDownId(firstToolbarAction.getId());
    }

    private boolean focusFirstToolbarAction() {
        return mActiveToolBar != null &&
                mActiveToolBar.getChildCount() > 0 &&
                mActiveToolBar.getChildAt(0).requestFocus();
    }

    static void releaseGrid(@Nullable Presenter presenter, @Nullable Presenter.ViewHolder viewHolder) {
        if (presenter != null && viewHolder != null) presenter.onUnbindViewHolder(viewHolder);
    }

    private void releaseGrid() {
        releaseGrid(mGridPresenter, mGridViewHolder);
        mGridViewHolder = null;
        mGridView = null;
    }

    public void setItem(BaseRowItem item) {
        if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) return;
        if (item != null) {
            binding.title.setText(item.getFullName(requireContext()));
            BaseItemDto baseItem = item.getBaseItem();
            binding.genres.setText(baseItem != null && baseItem.getGenres() != null ?
                    TextUtils.join(" / ", baseItem.getGenres()) : "");
            BaseItemDto badgeItem = item instanceof BaseItemDtoBaseRowItem ?
                    ((BaseItemDtoBaseRowItem) item).getStreamBadgeItem() : baseItem;
            InfoLayoutHelper.addInfoRow(requireContext(), badgeItem, binding.infoRow, true);
        } else {
            binding.title.setText("");
            binding.genres.setText("");
            binding.infoRow.removeAllViews();
        }
    }

    public class SortOption {
        public String name;
        public ItemSortBy value;
        public SortOrder order;

        public SortOption(String name, ItemSortBy value, SortOrder order) {
            this.name = name;
            this.value = value;
            this.order = order;
        }
    }

    private Map<Integer, SortOption> sortOptions;

    private SortOption getSortOption(ItemSortBy value) {
        for (SortOption sortOption : sortOptions.values()) {
            if (sortOption.value.equals(value)) return sortOption;
        }

        return new SortOption(getString(R.string.lbl_bracket_unknown), ItemSortBy.SORT_NAME, SortOrder.ASCENDING);
    }

    public void setFilterChoices(LibraryFilterChoices choices) {
        mFilterChoices = choices;
        setStatusText(mainTitle);
    }

    public void setStatusText(String folderName) {
        String text = getString(R.string.lbl_showing) + " ";
        FilterOptions filters = mAdapter.getFilters();
        if (filters == null || filters.isEmpty()) {
            text += getString(R.string.lbl_all_items);
        } else {
            text += LibraryFilterSummaryKt.summary(filters, requireContext(), mFilterChoices);
        }

        if (mAdapter.getStartLetter() != null) {
            text += " " + getString(R.string.lbl_starting_with) + " " + mAdapter.getStartLetter();
        }

        text += " " + getString(R.string.lbl_from) + " '" + folderName + "' " + getString(R.string.lbl_sorted_by) + " " +
                getSortOption(mAdapter.getSortBy()).name + " " + LibrarySortStateKt.getMenuArrow(mAdapter.getSortOrder());

        binding.statusText.setText(text);
    }

    final private OnItemViewSelectedListener mRowSelectedListener =
            new OnItemViewSelectedListener() {
                @Override
                public void onItemSelected(Presenter.ViewHolder itemViewHolder, Object item,
                                           RowPresenter.ViewHolder rowViewHolder, Row row) {
                    int position = getGridSelectedPosition();
                    Timber.v("row selected position %s", position);
                    if (position < 0) {
                        mGridView.post(BrowseGridFragment.this::applyPendingSelectedPosition);
                        return;
                    }
                    if (mRestoringSelectedPosition && mPendingSelectedPosition >= 0 && position != mPendingSelectedPosition) {
                        applyPendingSelectedPosition();
                        return;
                    }
                    if (position != mSelectedPosition) {
                        mSelectedPosition = position;
                    }
                    mPendingSelectedPosition = position;
                    // Update the counter
                    updateCounter(position + 1);
                    if (position >= 0) {
                        mSelectedListener.onItemSelected(itemViewHolder, item, rowViewHolder, row);
                    }
                }
            };

    public void updateCounter(int position) {
        if (mAdapter != null) {
            binding.counter.setText(MessageFormat.format("{0} | {1}", position, mAdapter.getTotalItems()));
        }
    }

    private void setRowDef(final BrowseRowDef rowDef) {
        if (mRowDef == null || mRowDef.hashCode() != rowDef.hashCode()) {
            mDirty = true;
        }
        mRowDef = rowDef;
    }

    private double getCardWidthBy(final double cardHeight, ImageType imageType, BaseItemDto folder) {
        switch (imageType) {
            case POSTER:
                // special handling for square posters
                BaseItemKind fType = folder.getType();
                if (fType == BaseItemKind.AUDIO || fType == BaseItemKind.GENRE || fType == BaseItemKind.MUSIC_ALBUM || fType == BaseItemKind.MUSIC_ARTIST || fType == BaseItemKind.MUSIC_GENRE) {
                    return cardHeight;
                } else if (fType == BaseItemKind.COLLECTION_FOLDER && CollectionType.MUSIC.equals(folder.getCollectionType())) {
                    return cardHeight;
                } else {
                    return cardHeight * ImageHelper.ASPECT_RATIO_2_3;
                }
            case THUMB:
                return cardHeight * ImageHelper.ASPECT_RATIO_16_9;
            case BANNER:
                return cardHeight * ImageHelper.ASPECT_RATIO_BANNER;
            default:
                throw new IllegalStateException("Unexpected value: " + imageType);
        }
    }

    private double getCardHeightBy(final double cardWidth, ImageType imageType, BaseItemDto folder) {
        switch (imageType) {
            case POSTER:
                // special handling for square posters
                BaseItemKind fType = folder.getType();
                if (fType == BaseItemKind.AUDIO || fType == BaseItemKind.GENRE || fType == BaseItemKind.MUSIC_ALBUM || fType == BaseItemKind.MUSIC_ARTIST || fType == BaseItemKind.MUSIC_GENRE) {
                    return cardWidth;
                } else if (fType == BaseItemKind.COLLECTION_FOLDER && CollectionType.MUSIC.equals(folder.getCollectionType())) {
                    return cardWidth;
                } else {
                    return cardWidth / ImageHelper.ASPECT_RATIO_2_3;
                }
            case THUMB:
                return cardWidth / ImageHelper.ASPECT_RATIO_16_9;
            case BANNER:
                return cardWidth / ImageHelper.ASPECT_RATIO_BANNER;
            default:
                throw new IllegalArgumentException("Unexpected value: " + imageType);
        }
    }

    private void setDefaultGridRowCols(PosterSize posterSize, ImageType imageType) {
        if (mGridPresenter instanceof ComposeBrowseListPresenter) return;

        // HINT: use uneven Rows/Cols if possible, so selected middle lines up with TV middle!
        int spanCount;
        if (mGridPresenter instanceof ComposeVerticalGridPresenter) {
            switch (posterSize) {
                case SMALLEST:
                    spanCount = imageType.equals(ImageType.BANNER) ? 6 : imageType.equals(ImageType.THUMB) ? 11 : 15;
                    break;
                case SMALL:
                    spanCount = imageType.equals(ImageType.BANNER) ? 5 : imageType.equals(ImageType.THUMB) ? 9 : 13;
                    break;
                case MED:
                    spanCount = imageType.equals(ImageType.BANNER) ? 4 : imageType.equals(ImageType.THUMB) ? 7 : 11;
                    break;
                case LARGE:
                    spanCount = imageType.equals(ImageType.BANNER) ? 3 : imageType.equals(ImageType.THUMB) ? 5 : 7;
                    break;
                case X_LARGE:
                    spanCount = imageType.equals(ImageType.BANNER) ? 2 : imageType.equals(ImageType.THUMB) ? 3 : 5;
                    break;
                default:
                    throw new IllegalStateException("Unexpected value: " + mPosterSizeSetting);
            }
        } else if (mGridPresenter instanceof HorizontalGridPresenter) {
            switch (posterSize) {
                case SMALLEST:
                    spanCount = imageType.equals(ImageType.BANNER) ? 13 : imageType.equals(ImageType.THUMB) ? 7 : 5;
                    break;
                case SMALL:
                    spanCount = imageType.equals(ImageType.BANNER) ? 11 : imageType.equals(ImageType.THUMB) ? 6 : 4;
                    break;
                case MED:
                    spanCount = imageType.equals(ImageType.BANNER) ? 9 : imageType.equals(ImageType.THUMB) ? 5 : 3;
                    break;
                case LARGE:
                    spanCount = imageType.equals(ImageType.BANNER) ? 7 : imageType.equals(ImageType.THUMB) ? 4 : 2;
                    break;
                case X_LARGE:
                    spanCount = imageType.equals(ImageType.BANNER) ? 5 : imageType.equals(ImageType.THUMB) ? 2 : 1;
                    break;
                default:
                    throw new IllegalStateException("Unexpected value: " + mPosterSizeSetting);
            }
        } else {
            return;
        }
        ((BrowseCardGridPresenter) mGridPresenter).setSpanCount(spanCount);
    }

    private void setAutoCardGridValues() {
        if (mGridPresenter == null) {
            Timber.e("Invalid presenter, cannot calculate CardGridValues");
            return;
        }
        if (mGridPresenter instanceof ComposeBrowseListPresenter) {
            mCardHeight = BROWSE_LIST_THUMBNAIL_HEIGHT_DP;
            mGridItemSpacingHorizontal = 0;
            mGridItemSpacingVertical = resolveBrowseGridSpacing(6, mCardSpacing);
            mGridPaddingLeft = 0;
            mGridPaddingTop = 12;
            mCardsScreenEst = Math.max(mGridHeight / (mCardHeight + mGridItemSpacingVertical), MIN_NUM_CARDS);
            mCardsScreenStride = mCardsScreenEst;
            return;
        }
        double cardScaling = Math.max(mCardFocusScale - 1.0, 0.0);
        int cardHeightInt = 100;
        int spacingHorizontalInt = 0;
        int spacingVerticalInt = 0;
        int paddingLeftInt = 0;
        int paddingTopInt = 0;
        int numRows = 0;
        int numCols = 0;
        int numCardsScreen = 0; // number of cards visible, including cutoff's

        if (mGridPresenter instanceof HorizontalGridPresenter) {
            numRows = ((BrowseCardGridPresenter) mGridPresenter).getSpanCount();
            if (numRows == 1) { // reduce size so minimal cards are shown
                numRows = 0;
                numCols = MIN_NUM_CARDS;
            }
        } else if (mGridPresenter instanceof ComposeVerticalGridPresenter) {
            numCols = ((BrowseCardGridPresenter) mGridPresenter).getSpanCount();
        }

        if (numRows > 0) {
            double paddingPct = cardScaling / numRows;
            double spacingPct = ((paddingPct / 2.0) * CARD_SPACING_PCT) * (numRows - 1);

            double wastedSpacePct = paddingPct + spacingPct;
            double usableCardSpace = mGridHeight / (1.0 + wastedSpacePct); // decrease size
            double rowHeight = usableCardSpace / numRows;

            // fix any rounding errors and make pixel perfect
            int rowHeightInt = (int) Math.round(rowHeight);
            cardHeightInt = getHorizontalBrowseCardHeight(rowHeightInt, mShowCardTitles);
            double cardPaddingTopBottomAdj = rowHeightInt * cardScaling;
            spacingVerticalInt = Math.max((int) (Math.round((cardPaddingTopBottomAdj / 2.0) * CARD_SPACING_PCT)), 0); // round spacing
            int paddingTopBottomInt = mGridHeight - ((rowHeightInt * numRows) + (spacingVerticalInt * (numRows - 1)));
            paddingTopInt = Math.max(paddingTopBottomInt / 2, 0);

            int sumSize = (rowHeightInt * numRows) + (spacingVerticalInt * (numRows - 1)) + (paddingTopInt * 2);
            if (Math.abs(sumSize - mGridHeight) > 2) {
                Timber.w("setAutoCardGridValues calculation delta > 2, something is off GridHeight <%s> sumSize <%s>!", mGridHeight, sumSize);
            }
            int cardWidthInt = (int) getCardWidthBy(cardHeightInt, mImageType, mFolder);
            paddingLeftInt = (int) Math.round((cardWidthInt * cardScaling) / 2.0);
            spacingHorizontalInt = Math.max((int) (Math.round(paddingLeftInt * CARD_SPACING_PCT)), 0); // round spacing
            if (mImageType == ImageType.BANNER) {
                spacingHorizontalInt = Math.max((int) (Math.round(paddingLeftInt * CARD_SPACING_HORIZONTAL_BANNER_PCT)), 0); // round spacing
            }
            int cardsCol = (int) Math.round(((double) mGridWidth / (cardWidthInt + spacingHorizontalInt)) + 0.5);
            mCardsScreenEst = numRows * cardsCol;
            mCardsScreenStride = numRows;
        } else if (numCols > 0) {
            double paddingPct = cardScaling / numCols;
            double spacingPct = ((paddingPct / 2.0) * CARD_SPACING_PCT) * (numCols - 1);
            if (mImageType == ImageType.BANNER) {
                spacingPct = ((paddingPct / 2.0) * CARD_SPACING_HORIZONTAL_BANNER_PCT) * (numCols - 1);
            }

            double wastedSpacePct = paddingPct + spacingPct;
            double usableCardSpace = mGridWidth / (1.0 + wastedSpacePct); // decrease size
            double cardWidth = usableCardSpace / numCols;

            // fix any rounding errors and make pixel perfect
            cardHeightInt = (int) Math.round(getCardHeightBy(cardWidth, mImageType, mFolder));
            int cardWidthInt = (int) getCardWidthBy(cardHeightInt, mImageType, mFolder);
            double cardPaddingLeftRightAdj = cardWidthInt * cardScaling;
            spacingHorizontalInt = Math.max((int) (Math.round((cardPaddingLeftRightAdj / 2.0) * CARD_SPACING_PCT)), 0); // round spacing
            if (mImageType == ImageType.BANNER) {
                spacingHorizontalInt = Math.max((int) (Math.round((cardPaddingLeftRightAdj / 2.0) * CARD_SPACING_HORIZONTAL_BANNER_PCT)), 0); // round spacing
            }
            int paddingLeftRightInt = mGridWidth - ((cardWidthInt * numCols) + (spacingHorizontalInt * (numCols - 1)));
            paddingLeftInt = Math.max(paddingLeftRightInt / 2, 0);

            int sumSize = (cardWidthInt * numCols) + (spacingHorizontalInt * (numCols - 1)) + (paddingLeftInt * 2);
            if (Math.abs(sumSize - mGridWidth) > 2) {
                Timber.w("setAutoCardGridValues calculation delta > 2, something is off GridWidth <%s> sumSize <%s>!", mGridWidth, sumSize);
            }
            paddingTopInt = (int) Math.round((cardHeightInt * cardScaling) / 2.0);
            spacingVerticalInt = Math.max((int) (Math.round(paddingTopInt * CARD_SPACING_PCT)), 0); // round spacing
            int cardsRow = (int) Math.round(((double) mGridHeight / (cardHeightInt + spacingVerticalInt)) + 0.5);
            mCardsScreenEst = numCols * cardsRow;
            mCardsScreenStride = numCols;
        }

        Timber.v("numCardsScreen <%s>", numCardsScreen);

        if (mCardHeight != cardHeightInt) {
            mDirty = true;
        }
        mCardHeight = cardHeightInt;
        mGridItemSpacingHorizontal = resolveBrowseGridSpacing(spacingHorizontalInt, mCardSpacing);
        mGridItemSpacingVertical = resolveBrowseGridSpacing(spacingVerticalInt, mCardSpacing);
        mGridPaddingLeft = paddingLeftInt;
        mGridPaddingTop = paddingTopInt;
    }

    private void setupQueries() {
        if (mFolder.getType() == BaseItemKind.USER_VIEW || mFolder.getType() == BaseItemKind.COLLECTION_FOLDER) {
            CollectionType type = mFolder.getCollectionType() != null ? mFolder.getCollectionType() : CollectionType.UNKNOWN;
            if (type == CollectionType.MUSIC) {
                //Special queries needed for album artists
                String includeType = getArguments().getString(Extras.IncludeType, null);
                if ("AlbumArtist".equals(includeType)) {
                    setRowDef(new BrowseRowDef("", BrowsingUtils.createAlbumArtistsRequest(mParentId), CHUNK_SIZE_MINIMUM, new ChangeTriggerType[]{}));
                    return;
                } else if ("Artist".equals(includeType)) {
                    setRowDef(new BrowseRowDef("", BrowsingUtils.createArtistsRequest(mParentId), CHUNK_SIZE_MINIMUM, new ChangeTriggerType[]{}));
                    return;
                }
            }
        }

        setRowDef(new BrowseRowDef("", BrowsingUtils.createBrowseGridItemsRequest(mFolder), CHUNK_SIZE_MINIMUM, false, true));
    }

    @Override
    public void onResume() {
        super.onResume();

        if (!mPreferencesLoaded) {
            justLoaded = false;
            return;
        }

        if (mAlphabetPickerController != null) mAlphabetPickerController.cancel();

        PosterSize posterSizeSetting = libraryPreferences.get(LibraryPreferences.Companion.getPosterSize());
        ImageType imageType = libraryPreferences.get(LibraryPreferences.Companion.getImageType());
        GridDirection gridDirection = libraryPreferences.get(LibraryPreferences.Companion.getGridDirection());
        LibraryCardSpacing cardSpacing = libraryPreferences.get(LibraryPreferences.Companion.getCardSpacing());
        LibraryViewStyle viewStyle = libraryPreferences.get(LibraryPreferences.Companion.getViewStyle());
        boolean showCardTitles = libraryPreferences.get(LibraryPreferences.Companion.getShowCardTitles());
        if (viewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE) {
            imageType = ImageType.POSTER;
            showCardTitles = false;
        }

        if (mImageType != imageType || mPosterSizeSetting != posterSizeSetting || mGridDirection != gridDirection ||
                mCardSpacing != cardSpacing || mViewStyle != viewStyle || mShowCardTitles != showCardTitles || mDirty) {
            determiningPosterSize = true;
            unbindGrid();

            mImageType = imageType;
            mPosterSizeSetting = posterSizeSetting;
            mGridDirection = gridDirection;
            mCardSpacing = cardSpacing;
            mViewStyle = viewStyle;
            mShowCardTitles = showCardTitles;

            if (mViewStyle == LibraryViewStyle.KALEIDESCAPE_STYLE && !(mGridPresenter instanceof KaleidescapeStylePresenter)) {
                setGridPresenter(new KaleidescapeStylePresenter());
            } else if (mViewStyle == LibraryViewStyle.DENSE_LIST && !(mGridPresenter instanceof ComposeBrowseListPresenter)) {
                setGridPresenter(new ComposeBrowseListPresenter());
            } else if (mViewStyle == LibraryViewStyle.CARDS && mGridDirection.equals(GridDirection.VERTICAL) &&
                    !(mGridPresenter instanceof ComposeVerticalGridPresenter)) {
                setGridPresenter(new ComposeVerticalGridPresenter());
            } else if (mViewStyle == LibraryViewStyle.CARDS && mGridDirection.equals(GridDirection.HORIZONTAL) &&
                    (!(mGridPresenter instanceof HorizontalGridPresenter) || mGridPresenter instanceof KaleidescapeStylePresenter)) {
                setGridPresenter(new HorizontalGridPresenter());
            }
            setDefaultGridRowCols(mPosterSizeSetting, mImageType);
            setAutoCardGridValues();
            configureNavigationControls();
            createGrid();
            loadGrid();
            addTools();
            determiningPosterSize = false;
        }

        if (!justLoaded) {
            //Re-retrieve anything that needs it but delay slightly so we don't take away gui landing
            if (mAdapter != null) {
                mHandler.postDelayed(() -> {
                    if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED))
                        return;

                    if (mAdapter != null && mAdapter.size() > 0) {
                        int selectedPosition = mSelectedPosition;
                        if (mAdapter.ReRetrieveIfNeeded()) {
                            if (selectedPosition >= 0) mPendingSelectedPosition = selectedPosition;
                        } else {
                            refreshCurrentItem();
                        }
                    }
                }, 500);
            }
        } else {
            justLoaded = false;
        }
        updateAlphabetPickerVisibility();
        restoreOverlayFocus();
    }

    private void restoreOverlayFocus() {
        if (binding == null || mOverlayFocusTarget == OVERLAY_FOCUS_NONE) return;

        ImageButton target = mOverlayFocusTarget == OVERLAY_FOCUS_FILTERS ? mFilterButton : mSettingsButton;
        mOverlayFocusTarget = OVERLAY_FOCUS_NONE;
        if (target != null) target.post(target::requestFocus);
    }

    private void buildAdapter() {
        cancelImagePrefetches();
        if (mAdapter != null) mAdapter.cancelRetrieval();
        mCardPresenter = new CardPresenter(
                false,
                mImageType,
                mCardHeight,
                true,
                shouldShowBrowseCardInfo(mViewStyle, mShowCardTitles)
        );
        mPendingSelectedPosition = -1;

        Timber.d("buildAdapter cardHeight <%s> getCardWidthBy <%s> chunks <%s> type <%s>", mCardHeight, (int) getCardWidthBy(mCardHeight, mImageType, mFolder), mRowDef.getChunkSize(), mRowDef.getQueryType().toString());

        // adapt chunk size if needed
        int chunkSize = mRowDef.getChunkSize();
        if (mCardsScreenEst > 0 && mCardsScreenEst >= chunkSize) {
            chunkSize = Math.min(mCardsScreenEst + mCardsScreenStride, 150); // cap at 150
            Timber.d("buildAdapter adjusting chunkSize to <%s> screenEst <%s>", chunkSize, mCardsScreenEst);
        }
        switch (mRowDef.getQueryType()) {
            case NextUp:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getNextUpQuery(), true, mCardPresenter, null);
                break;
            case Views:
                mAdapter = new ItemRowAdapter(requireContext(), GetUserViewsRequest.INSTANCE, mCardPresenter, null);
                break;
            case SimilarSeries:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getSimilarQuery(), QueryType.SimilarSeries, mCardPresenter, null);
                break;
            case SimilarMovies:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getSimilarQuery(), QueryType.SimilarMovies, mCardPresenter, null);
                break;
            case LiveTvChannel:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getTvChannelQuery(), 40, mCardPresenter, null);
                break;
            case LiveTvProgram:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getProgramQuery(), mCardPresenter, null, mRowDef.getLiveTvProgramSelectAction());
                break;
            case LiveTvRecording:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getRecordingQuery(), chunkSize, mCardPresenter, null);
                break;
            case Artists:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getArtistsQuery(), chunkSize, mCardPresenter, null);
                break;
            case AlbumArtists:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getAlbumArtistsQuery(), chunkSize, mCardPresenter, null);
                break;
            default:
                mAdapter = new ItemRowAdapter(requireContext(), mRowDef.getQuery(), chunkSize, mRowDef.getPreferParentThumb(), mRowDef.isStaticHeight(), mCardPresenter, null);
                break;
        }
        mDirty = false;

        FilterOptions filters = mTemporaryFilters != null ? mTemporaryFilters : FilterOptions.fromStored(
                libraryPreferences.get(LibraryPreferences.Companion.getFilters()),
                libraryPreferences.get(LibraryPreferences.Companion.getFilterFavoritesOnly()),
                libraryPreferences.get(LibraryPreferences.Companion.getFilterUnwatchedOnly())
        );

        mAdapter.setRetrieveFinishedListener(new EmptyResponse(getLifecycle()) {
            @Override
            public void onResponse() {
                if (!isActive()) return;
                setStatusText(mainTitle);
                if (mCurrentItem == null) { // don't mess-up pos via loadMoreItemsIfNeeded
                    setItem(null);
                    updateCounter(mAdapter.getTotalItems() > 0 ? 1 : 0);
                }
                updateAlphabetPickerVisibility();
                if (mQueryChangePending) {
                    int position = nextSelectionAfterQueryChange(mAdapter.getItemsLoaded());
                    mQueryChangePending = false;
                    mSelectedPosition = position;
                    mPendingSelectedPosition = position;
                    FilterOptions activeFilters = mAdapter.getFilters();
                    if (shouldKeepToolbarFocusable(
                            mAdapter.getItemsLoaded(),
                            activeFilters != null && !activeFilters.isEmpty()
                    ) && mFilterButton != null) {
                        mFilterButton.post(mFilterButton::requestFocus);
                    }
                }
                if (mAdapter.getItemsLoaded() == 0) {
                    binding.toolBar.requestFocus();
                    mGridView.setFocusable(false);
                    mHandler.postDelayed(() -> {
                        if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED))
                            return;

                        binding.title.setText(mainTitle);
                    }, 500);
                } else if (mGridView != null) {
                    mGridView.setFocusable(true);
                    applyPendingSelectedPosition();
                    keepGridFocused();
                }
            }
        });
        mAdapter.setFilters(filters);

        updateAdapter();
    }

    public void loadGrid() {
        boolean adapterRebuilt = mCardPresenter == null || mAdapter == null || mDirty;
        if (adapterRebuilt) {
            buildAdapter();
        }

        mAdapter.setSorting(
                libraryPreferences.get(LibraryPreferences.Companion.getSortBy()),
                libraryPreferences.get(LibraryPreferences.Companion.getSortOrder())
        );
        if (mSelectedPosition >= 0) mPendingSelectedPosition = mSelectedPosition;
        if (shouldRetrieveGrid(adapterRebuilt, mQueryChangePending, mAdapter.getItemsLoaded())) {
            mAdapter.Retrieve();
        } else {
            applyPendingSelectedPosition();
            setStatusText(mainTitle);
            updateCounter(mSelectedPosition + 1);
            keepGridFocused();
        }
        updateAlphabetPickerVisibility();
    }

    private ImageButton mSortButton;
    private ImageButton mFilterButton;
    private ImageButton mSettingsButton;
    private ViewGroup mActiveToolBar;

    private void updateDisplayPrefs() {
        // Shortcut filters belong to this browser visit, so leave the library's saved filters alone.
        if (mTemporaryFilters != null) mTemporaryFilters = mAdapter.getFilters();
        CoroutineUtils.runOnLifecycle(getLifecycle(), (coroutineScope, continuation) -> {
            if (mTemporaryFilters == null) {
                libraryPreferences.set(LibraryPreferences.Companion.getFilterFavoritesOnly(), mAdapter.getFilters().isFavoriteOnly());
                libraryPreferences.set(LibraryPreferences.Companion.getFilterUnwatchedOnly(), mAdapter.getFilters().isUnwatchedOnly());
                libraryPreferences.set(LibraryPreferences.Companion.getFilters(), mAdapter.getFilters().encode());
            }
            libraryPreferences.set(LibraryPreferences.Companion.getSortBy(), mAdapter.getSortBy());
            libraryPreferences.set(LibraryPreferences.Companion.getSortOrder(), mAdapter.getSortOrder());
            return libraryPreferences.commit(continuation);
        });
    }

    private void addTools() {
        binding.toolBar.removeAllViews();
        binding.verticalToolBar.removeAllViews();

        int size = Utils.convertDpToPixel(requireContext(), 26);
        int padding = Utils.convertDpToPixel(requireContext(), 3);

        if (mTemporaryFilters == null && (mFolder.getCollectionType() == CollectionType.MOVIES || mFolder.getCollectionType() == CollectionType.TVSHOWS)) {
            Button genresButton = new Button(requireContext(), null, 0, R.style.Button_Default);
            genresButton.setText(R.string.lbl_genres);
            genresButton.setAllCaps(false);
            genresButton.setTextSize(14);
            genresButton.setSingleLine(true);
            genresButton.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_masks, 0, 0, 0);
            genresButton.setCompoundDrawableTintList(genresButton.getTextColors());
            int horizontalPadding = Utils.convertDpToPixel(requireContext(), 8);
            genresButton.setPadding(horizontalPadding, 0, horizontalPadding, 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, size);
            params.setMarginEnd(horizontalPadding);
            genresButton.setLayoutParams(params);
            genresButton.setOnClickListener(v -> navigationRepository.getValue().navigate(Destinations.INSTANCE.libraryByGenres(
                    mFolder, (mFolder.getCollectionType() == CollectionType.TVSHOWS ? BaseItemKind.SERIES : BaseItemKind.MOVIE).getSerialName()
            )));
            binding.toolBar.setVisibility(View.VISIBLE);
            binding.toolBar.addView(genresButton);
        }

        mSortButton = new ImageButton(requireContext(), null, 0, R.style.Button_Icon);
        mSortButton.setImageResource(R.drawable.ic_sort);
        configureToolButton(mSortButton, size, padding);
        mSortButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                //Create sort menu
                PopupMenu sortMenu = new PopupMenu(getActivity(), mActiveToolBar, Gravity.END);
                for (Map.Entry<Integer, SortOption> entry : sortOptions.entrySet()) {
                    boolean active = entry.getValue().value.equals(mAdapter.getSortBy());
                    String label = entry.getValue().name + (active ? " " + LibrarySortStateKt.getMenuArrow(mAdapter.getSortOrder()) : "");
                    MenuItem item = sortMenu.getMenu().add(0, entry.getKey(), entry.getKey(), label);
                    item.setChecked(active);
                }
                sortMenu.getMenu().setGroupCheckable(0, true, true);
                sortMenu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
                    @Override
                    public boolean onMenuItemClick(MenuItem item) {
                        SortOption selected = Objects.requireNonNull(sortOptions.get(item.getItemId()));
                        LibrarySortState next = LibrarySortStateKt.selectSort(
                                new LibrarySortState(mAdapter.getSortBy(), mAdapter.getSortOrder()),
                                new LibrarySortOption(selected.value, selected.order)
                        );
                        prepareForQueryChange();
                        mAdapter.setSorting(next.getField(), next.getDirection());
                        mAdapter.Retrieve();
                        item.setChecked(true);
                        updateDisplayPrefs();
                        return true;
                    }
                });
                sortMenu.show();
            }
        });
        mSortButton.setContentDescription(getString(R.string.lbl_sort_by));

        mActiveToolBar.addView(mSortButton);

        if (mRowDef.getQueryType() == QueryType.Items) {
            MutableStateFlow<Boolean> filtersVisible = BrowseGridFragmentHelperKt.createFiltersVisibility(BrowseGridFragment.this);
            mFilterButton = new ImageButton(requireContext(), null, 0, R.style.Button_Icon);
            mFilterButton.setImageResource(R.drawable.ic_filter_list);
            mFilterButton.setActivated(mAdapter.getFilters() != null && !mAdapter.getFilters().isEmpty());
            configureToolButton(mFilterButton, size, padding);
            mFilterButton.setOnClickListener(v -> {
                mOverlayFocusTarget = OVERLAY_FOCUS_FILTERS;
                filtersVisible.setValue(true);
            });
            mFilterButton.setContentDescription(getString(R.string.filters));
            mActiveToolBar.addView(mFilterButton);

            Set<BaseItemKind> includeTypes = new HashSet<>();
            if (mRowDef.getQuery().getIncludeItemTypes() != null) {
                includeTypes.addAll(mRowDef.getQuery().getIncludeItemTypes());
            }
            BrowseGridFragmentHelperKt.addFilters(
                    BrowseGridFragment.this,
                    binding.filters,
                    filtersVisible,
                    () -> mAdapter.getFilters() != null ? mAdapter.getFilters() : new FilterOptions(),
                    mParentId,
                    includeTypes,
                    filters -> {
                        applyFilters(filters);
                        return Unit.INSTANCE;
                    }
            );
        } else {
            mFilterButton = null;
        }

        if (mFolder.getDisplayPreferencesId() != null) {
            MutableStateFlow<Boolean> settingsVisible = BrowseGridFragmentHelperKt.createSettingsVisibility(BrowseGridFragment.this);
            mSettingsButton = new ImageButton(requireContext(), null, 0, R.style.Button_Icon);
            mSettingsButton.setImageResource(R.drawable.ic_settings);
            configureToolButton(mSettingsButton, size, padding);
            mSettingsButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    mOverlayFocusTarget = OVERLAY_FOCUS_SETTINGS;
                    settingsVisible.setValue(true);
                }
            });
            mSettingsButton.setContentDescription(getString(R.string.lbl_settings));
            mActiveToolBar.addView(mSettingsButton);
            BrowseGridFragmentHelperKt.addSettings(BrowseGridFragment.this, binding.settings, mFolder.getId(), mFolder.getDisplayPreferencesId(), settingsVisible);
        }

        configureNavigationControlsFocus();
    }

    private void prepareForQueryChange() {
        cancelSelectionRestore();
        mSelectedPosition = -1;
        mPendingSelectedPosition = -1;
        mCurrentItem = null;
        mQueryChangePending = true;
    }

    private void applyFilters(FilterOptions filters) {
        if (!shouldApplyLibraryFilters(mAdapter.getFilters(), filters)) return;
        prepareForQueryChange();
        mAdapter.setFilters(filters);
        if (mFilterButton != null) mFilterButton.setActivated(!filters.isEmpty());
        mAdapter.Retrieve();
        updateAlphabetPickerVisibility();
        updateDisplayPrefs();
    }

    private void configureToolButton(ImageButton button, int size, int padding) {
        button.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        button.setPadding(padding, padding, padding, padding);
        button.setAdjustViewBounds(true);
    }

    private void setupEventListeners() {
        if (mGridPresenter != null) {
            if (mGridPresenter instanceof HorizontalGridPresenter)
                ((HorizontalGridPresenter) mGridPresenter).setOnItemViewClickedListener(mClickedListener);
            else if (mGridPresenter instanceof ComposeBrowseListPresenter)
                ((ComposeBrowseListPresenter) mGridPresenter).setOnItemViewClickedListener(mClickedListener);
            else if (mGridPresenter instanceof ComposeVerticalGridPresenter)
                ((ComposeVerticalGridPresenter) mGridPresenter).setOnItemViewClickedListener(mClickedListener);
        }
        mClickedListener.registerListener(new ItemViewClickedListener());
        mSelectedListener.registerListener(new ItemViewSelectedListener());

        CoroutineUtils.readCustomMessagesOnLifecycle(getLifecycle(), customMessageRepository.getValue(), message -> {
            if (message.equals(CustomMessage.RefreshCurrentItem.INSTANCE)) refreshCurrentItem();
            return null;
        });
    }

    private void refreshCurrentItem() {
        if (mCurrentItem == null) return;
        Timber.d("Refresh item \"%s\"", mCurrentItem.getFullName(requireContext()));
        ItemRowAdapterHelperKt.refreshItem(mAdapter, api.getValue(), this, mCurrentItem, refreshedItem -> {
            updateAlphabetPickerVisibility();
            //Now - if filtered make sure we still pass
            FilterOptions filters = mAdapter.getFilters();
            if (filters == null || refreshedItem == null) return Unit.INSTANCE;
            mCurrentItem = refreshedItem;
            if (shouldRemoveFilteredItem(filters, refreshedItem.isFavorite(), refreshedItem.isPlayed())) {
                // if we are about to remove the current item, throw focus to toolbar so framework doesn't crash
                mActiveToolBar.requestFocus();
                int removedPosition = mAdapter.indexOf(refreshedItem);
                if (removedPosition >= 0) {
                    mAdapter.remove(refreshedItem);
                    mAdapter.setTotalItems(Math.max(0, mAdapter.getTotalItems() - 1));
                    updateCounter(Math.min(removedPosition + 1, mAdapter.getTotalItems()));
                }
                mCurrentItem = null;
            }
            return Unit.INSTANCE;
        });
    }

    private final class ItemViewClickedListener implements OnItemViewClickedListener {
        @Override
        public void onItemClicked(final Presenter.ViewHolder itemViewHolder, Object item,
                                  RowPresenter.ViewHolder rowViewHolder, Row row) {

            if (!(item instanceof BaseRowItem)) return;
            itemLauncher.getValue().launch((BaseRowItem) item, mAdapter, requireContext());
        }
    }

    private final Runnable mDelayedSetItem = new Runnable() {
        @Override
        public void run() {
            if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;

            setItem(mCurrentItem);
        }
    };

    private final Runnable mDelayedSetBackground = new Runnable() {
        @Override
        public void run() {
            if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;

            backgroundService.getValue().setBackground(mCurrentItem.getBaseItem());
        }
    };

    private final class ItemViewSelectedListener implements OnItemViewSelectedListener {
        @Override
        public void onItemSelected(Presenter.ViewHolder itemViewHolder, Object item,
                                   RowPresenter.ViewHolder rowViewHolder, Row row) {
            mHandler.removeCallbacks(mDelayedSetItem);
            mHandler.removeCallbacks(mDelayedSetBackground);
            binding.genres.setText("");
            binding.infoRow.removeAllViews();
            if (!(item instanceof BaseRowItem)) {
                mCurrentItem = null;
                binding.title.setText(mainTitle);
                //fill in default background
                backgroundService.getValue().clearBackgrounds();
            } else {
                mCurrentItem = (BaseRowItem) item;
                binding.title.setText(mCurrentItem.getName(requireContext()));
                if (mViewStyle != LibraryViewStyle.KALEIDESCAPE_STYLE) {
                    mHandler.postDelayed(mDelayedSetItem, VIEW_SELECT_UPDATE_DELAY);
                    mHandler.postDelayed(mDelayedSetBackground, BACKGROUND_UPDATE_DELAY);
                }

                int position = mAdapter.indexOf(mCurrentItem);
                if (!determiningPosterSize)
                    mAdapter.loadMoreItemsIfNeeded(position);
                prefetchCardImages(position);
            }
        }
    }
}
