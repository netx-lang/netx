package pascal.netx.backend.optimization.model;

public final class Synchronizer extends Component {
    private final int stage;

    public Synchronizer(int index, int width, int stage) {
        super(index, Label.SYNC, width);
        this.stage = stage;
    }

    public int stage() {
        return stage;
    }
}
