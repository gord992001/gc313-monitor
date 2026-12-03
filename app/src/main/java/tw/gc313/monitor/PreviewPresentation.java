package tw.gc313.monitor;

enum PreviewPresentation {
    FIT("一般"),
    SMOOTH("平滑放大"),
    PIXEL("原始像素 1:1");

    final String label;

    PreviewPresentation(String label) {
        this.label = label;
    }

    Dimensions fit(int availableWidth, int availableHeight, int sourceWidth, int sourceHeight,
            boolean sourceKnown) {
        if (this == PIXEL && sourceKnown) {
            availableWidth = Math.min(availableWidth, sourceWidth);
            availableHeight = Math.min(availableHeight, sourceHeight);
        }
        double scale = Math.min((double) availableWidth / sourceWidth,
            (double) availableHeight / sourceHeight);
        return new Dimensions(Math.max(1, (int) Math.round(sourceWidth * scale)),
            Math.max(1, (int) Math.round(sourceHeight * scale)));
    }

    record Dimensions(int width, int height) {}
}
