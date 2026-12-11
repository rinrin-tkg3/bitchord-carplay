package com.music.bitchord.data.settings

/**
 * Selectable visual styles for the Now Playing seek bar.
 *
 * Persisted by [name] in AppSettings so reordering or adding styles later
 * never breaks saved preferences.
 */
enum class SeekBarStyle(val label: String, val subtitle: String) {
    CAPSULE(
        label = "デフォルト (カプセル)",
        subtitle = "Apple Music 風のスリムなカプセルバー",
    ),
    WAVY(
        label = "Material 3 ウェーブ (なみなみ)",
        subtitle = "Material 3 Expressive 公式ウェーブ＋縦ピルハンドル",
    ),
    MULTI_WAVE(
        label = "マルチウェーブ (重なり波)",
        subtitle = "2層の半透明ウェーブが位相をずらして揺らぐ立体デザイン",
    ),
    DASHED(
        label = "破線カプセル (ダッシュ)",
        subtitle = "再生済みカプセル＋縦バー、未再生部分が整列した破線になるスタイル",
    ),
    DOTTED_ARROW(
        label = "アロー＆ドット (矢印)",
        subtitle = "先端が矢印(→)になり、未再生部分がドットで連なるデザイン",
    ),
    WAVEFORM(
        label = "波形バー (Waveform)",
        subtitle = "縦の波形バーが再生位置に沿って色づくスタイル",
    ),
    DOT(
        label = "ドットつまみ (クラシック)",
        subtitle = "スリムなラインに丸いつまみが付くクラシックデザイン",
    ),
    GLOW(
        label = "ネオングロー",
        subtitle = "再生位置の先端が柔らかく発光するグラデーションビーム",
    ),
}
