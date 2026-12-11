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
        label = "ウェーブ (なみなみ)",
        subtitle = "再生済み部分が音楽に合わせて波打つ Pixel 風デザイン",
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
