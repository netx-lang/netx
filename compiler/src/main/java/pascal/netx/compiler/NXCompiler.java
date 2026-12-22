package pascal.netx.compiler;

import com.fasterxml.jackson.databind.JsonNode;
import pascal.netx.compiler.backend.Elaborator;
import pascal.netx.compiler.backend.analysis.circuit.CircuitAnalysisManager;
import pascal.netx.compiler.backend.analysis.circuit.cdc.CDCContract;
import pascal.netx.compiler.io.Configuration;
import pascal.netx.compiler.io.NxonDumper;
import pascal.netx.compiler.io.PackageManager;
import pascal.netx.compiler.model.ast.PackageNode;
import pascal.netx.compiler.model.circuit.scope.ComponentScope;
import pascal.netx.compiler.model.circuit.scope.PackageScope;
import pascal.netx.compiler.model.circuit.scope.RepoScope;
import pascal.netx.compiler.model.circuit.scope.binding.AttrBindList;
import pascal.netx.util.lang.Identifier;

/**
 * The compiler is responsible for compiling a NetX repository
 */
public final class NXCompiler {
    private final RepoScope repo;
    private final Configuration config;
    private final PackageManager manager;
    private IndexerManager indexer = new IndexerManager();
    private CDCContract contract = CDCContract.NONE;

    public NXCompiler(Configuration config, PackageManager manager) {
        this.config = config;
        this.manager = manager;
        this.repo = new RepoScope();
        repo.setManager(manager);
        repo.setCompiler(this);
        manager.setRepo(repo);
    }

    public IndexerManager getIndexer() {
        return indexer;
    }

    public static NXCompiler forSinglePackage(PackageNode node, Configuration config) {
        var manager = PackageManager.ofEmpty();
        manager.addPackage(node);
        return new NXCompiler(config, manager);
    }

    /** Use library contracts during CDC checking of each elaborated instance. */
    public NXCompiler withCDCContract(CDCContract contract) {
        this.contract = java.util.Objects.requireNonNull(contract);
        return this;
    }

    public void compile() {
        elaborate();
        for (var pack : repo.packages()) {
            new CircuitAnalysisManager(pack).analyze(contract);
        }
    }

    private JsonNode dump(PackageScope scope) {
        return new NxonDumper(scope).dump();
    }

    public JsonNode compileAndDump() {
        compile();
        return dump(repo.getTop());
    }

    public RepoScope elaborate() {
        PackageNode topPack;
        if (config.topPack() != null) {
            topPack = manager.resolvePackage(config.topPack());
        } else {
            topPack = manager.inferTopPack();
        }
        var scope = new Elaborator(repo, topPack, config).elaborate();
        repo.setTop(scope);
        repo.addChild(scope);
        return repo;
    }

    public ComponentScope elaborateComponent(PackageNode pack, Identifier top, AttrBindList parameters) {
        var newConfig = Configuration.builder().basedOn(config).withTop(top.name()).withArgs(parameters).build();
        var scope = new Elaborator(repo, pack, newConfig).elaborate();
        return scope.getTop();
    }

    public PackageManager getPackManager() {
        return manager;
    }

    /** Imported repositories share the parent compiler's numbering. */
    public NXCompiler asSubCompilerOf(NXCompiler parent) {
        this.indexer = parent.indexer;
        return this;
    }
}
