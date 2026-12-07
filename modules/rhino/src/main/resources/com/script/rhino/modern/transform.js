/* This helper only runs in the private compiler realm, never a book source realm. */
function legadoTransform(source, filename) {
    var parsed = Babel.transform(source, {
        ast: true, code: false, sourceType: "unambiguous", filename: filename,
        configFile: false, babelrc: false
    });
    var metadata = { functions: [], config: null, configError: null, imports: [], topLevelAwait: false };
    var names = Object.create(null), exported = [];
    parsed.ast.program.body.forEach(function(node) {
        if (node.type === "ImportDeclaration" || ((node.type === "ExportNamedDeclaration" || node.type === "ExportAllDeclaration") && node.source))
            metadata.imports.push(node.source.value);
    });
    function literal(node) {
        if (!node) throw Error("config must be a literal object");
        switch (node.type) {
            case "StringLiteral": case "NumericLiteral": case "BooleanLiteral": return node.value;
            case "NullLiteral": return null;
            case "TemplateLiteral":
                if (node.expressions.length === 0) return node.quasis[0].value.cooked;
                break;
            case "UnaryExpression":
                if ((node.operator === "-" || node.operator === "+") && node.argument.type === "NumericLiteral")
                    return node.operator === "-" ? -node.argument.value : node.argument.value;
                break;
            case "ArrayExpression": return node.elements.map(literal);
            case "ObjectExpression":
                var value = Object.create(null);
                node.properties.forEach(function(p) {
                    if (p.type !== "ObjectProperty" || p.computed || p.method) throw Error("config must contain literal properties");
                    var key = p.key.name === undefined ? p.key.value : p.key.name;
                    value[key] = literal(p.value);
                });
                return value;
        }
        throw Error("Modern source config must be a static literal; unsupported " + node.type);
    }
    parsed.ast.program.body.forEach(function(statement) {
        if (statement.type === "ExportNamedDeclaration") {
            (statement.specifiers || []).forEach(function(s) {
                if (s.local && s.exported) exported.push([s.local.name, s.exported.name || s.exported.value]);
            });
            statement = statement.declaration;
        }
        if (!statement) return;
        if (statement.type === "FunctionDeclaration" && statement.id) names[statement.id.name] = true;
        if (statement.type === "VariableDeclaration") statement.declarations.forEach(function(d) {
            if (d.id.type !== "Identifier") return;
            if (d.init && (d.init.type === "FunctionExpression" || d.init.type === "ArrowFunctionExpression")) names[d.id.name] = true;
            if (d.id.name === "config" || (d.id.name === "source" && metadata.config === null)) {
                if (d.init && d.init.type === "ObjectExpression") d.init.properties.forEach(function(p) {
                    if (p.type === "ObjectProperty" && !p.computed && (p.key.name === "lastUpdateTime" || p.key.value === "lastUpdateTime") && p.value.type === "NumericLiteral")
                        metadata.lastUpdateRange = [p.value.start, p.value.end];
                });
                try { metadata.config = literal(d.init); metadata.configError = null; }
                catch (e) { metadata.configError = String(e.message || e); }
            }
        });
    });
    exported.forEach(function(pair) { if (names[pair[0]]) names[pair[1]] = true; });
    metadata.functions = Object.keys(names);
    var output = Babel.transformFromAst(parsed.ast, source, {
        filename: filename, configFile: false, babelrc: false, sourceType: "unambiguous", ast: true, sourceMaps: true, sourceFileName: filename,
        presets: [["env", {targets: {ie: "11"}, modules: "commonjs"}]],
        plugins: ["transform-dynamic-import", function(babel) { var t=babel.types; return {visitor: {
            AwaitExpression: function(path) {
                if (!path.getFunctionParent()) metadata.topLevelAwait = true;
            },
            ForOfStatement: function(path) { if(path.node.await && !path.getFunctionParent()) metadata.topLevelAwait = true; },
            MetaProperty: function(path) {
                if(path.node.meta.name === "import") path.replaceWith(t.objectExpression([
                    t.objectProperty(t.identifier("url"),t.stringLiteral("legado:"+filename))
                ]));
            }
        }}; }],
        comments: false, compact: false, retainLines: false
    });
    if (metadata.topLevelAwait) {
        output = Babel.transformFromAst(output.ast, source, {
            filename: filename, configFile:false, babelrc:false, sourceMaps:true, sourceFileName:filename,
            presets:[["env",{targets:{ie:"11"},modules:false}]],
            plugins:[function(babel){var t=babel.types;return {visitor:{Program:{enter:function(path){
                var body=path.node.body;
                // Top-level-await sources still expose the established mainJs entry functions.
                if(filename === "/main.js") metadata.functions.concat(metadata.config ? ["config"] : []).forEach(function(name){
                    if(!/^[$A-Z_a-z][$0-9A-Z_a-z]*$/.test(name)) return;
                    body.push(t.ifStatement(t.binaryExpression("!==",t.unaryExpression("typeof",t.identifier(name)),t.stringLiteral("undefined")),
                        t.expressionStatement(t.assignmentExpression("=",t.memberExpression(t.identifier("exports"),t.stringLiteral(name),true),t.identifier(name)))));
                });
                var fn=t.functionExpression(null,[],t.blockStatement(body),false,true);
                path.node.body=[t.expressionStatement(t.assignmentExpression("=",t.memberExpression(t.identifier("module"),t.identifier("__legadoEvaluation")),t.callExpression(t.memberExpression(fn,t.identifier("call")),[t.thisExpression()])))];
                path.node.directives=[];
            }}}};}], comments:false,compact:false,retainLines:false
        });
    }
    return JSON.stringify({code: output.code, metadata: metadata, map: output.map});
}
