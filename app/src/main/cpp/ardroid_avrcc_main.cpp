#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <sstream>
#include <string>
#include <unistd.h>
#include <vector>

namespace ardroid_cc {

// -----------------------------------------------------------------------------
// Lexer & Diagnostics
// -----------------------------------------------------------------------------

enum class TokKind {
    Eof, Ident, Number, StringLit, CharLit,
    LParen, RParen, LBrace, RBrace, LBracket, RBracket,
    Semi, Comma, Dot,
    Plus, Minus, Star, Slash, Percent,
    Amp, Pipe, Caret, Tilde, Bang,
    Eq, EqEq, BangEq, Lt, Le, Gt, Ge,
    AmpAmp, PipePipe, PlusPlus, MinusMinus,
    Shl, Shr
};

struct Token {
    TokKind kind = TokKind::Eof;
    std::string text;
    long long numVal = 0;
    int line = 1;
    int col = 1;
};

struct Diagnostic {
    std::string file;
    int line = 1;
    int col = 1;
    std::string severity = "error";
    std::string message;
};

static bool parseNumberLiteral(const std::string& raw, long long& out) {
    if (raw.empty()) return false;
    try {
        size_t idx = 0;
        if (raw.size() > 2 && raw[0] == '0' && (raw[1] == 'b' || raw[1] == 'B')) {
            long long val = 0;
            for (size_t i = 2; i < raw.size(); ++i) {
                char c = raw[i];
                if (c == '0' || c == '1') val = (val << 1) | (c - '0');
                else if (c == 'u' || c == 'U' || c == 'l' || c == 'L') break;
                else return false;
            }
            out = val;
            return true;
        }
        out = std::stoll(raw, &idx, 0);
        return true;
    } catch (...) {
        return false;
    }
}

static std::string preprocessAndLex(
    const std::string& source,
    const std::string& fileName,
    const std::map<std::string, long long>& initialMacros,
    std::map<std::string, long long>& macrosOut,
    std::vector<Token>& tokens,
    std::vector<Diagnostic>& diags
) {
    macrosOut = initialMacros;
    // Standard Arduino constants
    macrosOut["HIGH"] = 1;
    macrosOut["LOW"] = 0;
    macrosOut["INPUT"] = 0;
    macrosOut["OUTPUT"] = 1;
    macrosOut["INPUT_PULLUP"] = 2;
    macrosOut["true"] = 1;
    macrosOut["false"] = 0;
    macrosOut["A0"] = 14;
    macrosOut["A1"] = 15;
    macrosOut["A2"] = 16;
    macrosOut["A3"] = 17;
    macrosOut["A4"] = 18;
    macrosOut["A5"] = 19;

    std::istringstream iss(source);
    std::string lineStr;
    int lineNo = 0;
    bool inBlockComment = false;

    while (std::getline(iss, lineStr)) {
        ++lineNo;
        size_t i = 0;
        size_t n = lineStr.size();
        while (i < n && std::isspace(static_cast<unsigned char>(lineStr[i]))) ++i;

        if (!inBlockComment && i < n && lineStr[i] == '#') {
            std::string rest = lineStr.substr(i + 1);
            std::istringstream dirStream(rest);
            std::string dir;
            dirStream >> dir;
            if (dir == "define") {
                std::string name, valTok;
                dirStream >> name >> valTok;
                if (!name.empty() && !valTok.empty()) {
                    long long v = 0;
                    if (parseNumberLiteral(valTok, v)) {
                        macrosOut[name] = v;
                    }
                }
            } else if (dir == "line") {
                int newLine = lineNo;
                if (dirStream >> newLine) {
                    lineNo = newLine - 1;
                }
            }
            continue;
        }

        while (i < n) {
            if (inBlockComment) {
                if (i + 1 < n && lineStr[i] == '*' && lineStr[i + 1] == '/') {
                    inBlockComment = false;
                    i += 2;
                } else {
                    ++i;
                }
                continue;
            }
            char c = lineStr[i];
            if (std::isspace(static_cast<unsigned char>(c))) { ++i; continue; }
            if (c == '/' && i + 1 < n && lineStr[i + 1] == '/') break;
            if (c == '/' && i + 1 < n && lineStr[i + 1] == '*') {
                inBlockComment = true;
                i += 2;
                continue;
            }

            int col = static_cast<int>(i + 1);
            if (std::isalpha(static_cast<unsigned char>(c)) || c == '_') {
                size_t start = i;
                while (i < n && (std::isalnum(static_cast<unsigned char>(lineStr[i])) || lineStr[i] == '_')) ++i;
                std::string ident = lineStr.substr(start, i - start);
                auto it = macrosOut.find(ident);
                if (it != macrosOut.end()) {
                    tokens.push_back({TokKind::Number, ident, it->second, lineNo, col});
                } else {
                    tokens.push_back({TokKind::Ident, ident, 0, lineNo, col});
                }
                continue;
            }
            if (std::isdigit(static_cast<unsigned char>(c))) {
                size_t start = i;
                while (i < n && (std::isalnum(static_cast<unsigned char>(lineStr[i])) || lineStr[i] == '_')) ++i;
                std::string numRaw = lineStr.substr(start, i - start);
                long long v = 0;
                if (!parseNumberLiteral(numRaw, v)) {
                    diags.push_back({fileName, lineNo, col, "error", "Invalid numeric literal '" + numRaw + "'"});
                }
                tokens.push_back({TokKind::Number, numRaw, v, lineNo, col});
                continue;
            }
            if (c == '"') {
                size_t start = ++i;
                std::string val;
                while (i < n && lineStr[i] != '"') {
                    if (lineStr[i] == '\\' && i + 1 < n) {
                        char esc = lineStr[++i];
                        if (esc == 'n') val.push_back('\n');
                        else if (esc == 'r') val.push_back('\r');
                        else if (esc == 't') val.push_back('\t');
                        else val.push_back(esc);
                    } else {
                        val.push_back(lineStr[i]);
                    }
                    ++i;
                }
                if (i >= n) {
                    diags.push_back({fileName, lineNo, static_cast<int>(start), "error", "Unterminated string literal"});
                } else {
                    ++i;
                }
                tokens.push_back({TokKind::StringLit, val, 0, lineNo, col});
                continue;
            }
            if (c == '\'') {
                size_t start = ++i;
                long long chVal = 0;
                if (i < n) {
                    if (lineStr[i] == '\\' && i + 1 < n) {
                        char esc = lineStr[++i];
                        chVal = (esc == 'n') ? '\n' : (esc == 'r') ? '\r' : (esc == 't') ? '\t' : esc;
                    } else {
                        chVal = static_cast<unsigned char>(lineStr[i]);
                    }
                    ++i;
                }
                if (i < n && lineStr[i] == '\'') ++i;
                else diags.push_back({fileName, lineNo, static_cast<int>(start), "error", "Malformed character literal"});
                tokens.push_back({TokKind::Number, "'c'", chVal, lineNo, col});
                continue;
            }

            std::string two = (i + 1 < n) ? lineStr.substr(i, 2) : "";
            if (two == "==") { tokens.push_back({TokKind::EqEq, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "!=") { tokens.push_back({TokKind::BangEq, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "<=") { tokens.push_back({TokKind::Le, two, 0, lineNo, col}); i += 2; continue; }
            if (two == ">=") { tokens.push_back({TokKind::Ge, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "&&") { tokens.push_back({TokKind::AmpAmp, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "||") { tokens.push_back({TokKind::PipePipe, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "++") { tokens.push_back({TokKind::PlusPlus, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "--") { tokens.push_back({TokKind::MinusMinus, two, 0, lineNo, col}); i += 2; continue; }
            if (two == "<<") { tokens.push_back({TokKind::Shl, two, 0, lineNo, col}); i += 2; continue; }
            if (two == ">>") { tokens.push_back({TokKind::Shr, two, 0, lineNo, col}); i += 2; continue; }

            TokKind singleKind = TokKind::Eof;
            switch (c) {
                case '(': singleKind = TokKind::LParen; break;
                case ')': singleKind = TokKind::RParen; break;
                case '{': singleKind = TokKind::LBrace; break;
                case '}': singleKind = TokKind::RBrace; break;
                case '[': singleKind = TokKind::LBracket; break;
                case ']': singleKind = TokKind::RBracket; break;
                case ';': singleKind = TokKind::Semi; break;
                case ',': singleKind = TokKind::Comma; break;
                case '.': singleKind = TokKind::Dot; break;
                case '+': singleKind = TokKind::Plus; break;
                case '-': singleKind = TokKind::Minus; break;
                case '*': singleKind = TokKind::Star; break;
                case '/': singleKind = TokKind::Slash; break;
                case '%': singleKind = TokKind::Percent; break;
                case '&': singleKind = TokKind::Amp; break;
                case '|': singleKind = TokKind::Pipe; break;
                case '^': singleKind = TokKind::Caret; break;
                case '~': singleKind = TokKind::Tilde; break;
                case '!': singleKind = TokKind::Bang; break;
                case '=': singleKind = TokKind::Eq; break;
                case '<': singleKind = TokKind::Lt; break;
                case '>': singleKind = TokKind::Gt; break;
                default:
                    diags.push_back({fileName, lineNo, col, "error", std::string("Unexpected character '") + c + "'"});
                    break;
            }
            if (singleKind != TokKind::Eof) {
                tokens.push_back({singleKind, std::string(1, c), 0, lineNo, col});
            }
            ++i;
        }
    }
    tokens.push_back({TokKind::Eof, "", 0, std::max(1, lineNo), 1});
    return fileName;
}

// -----------------------------------------------------------------------------
// Compact AST for Freestanding Embedded C / Arduino Subset
// -----------------------------------------------------------------------------

struct Expr {
    enum class Kind { Num, Var, StringLit, Call, Unary, Binary };
    Kind kind = Kind::Num;
    long long numVal = 0;
    std::string name;
    std::string op;
    std::vector<Expr> args;
    std::vector<Expr> children; // [0] for unary, [0],[1] for binary
};

struct Stmt {
    enum class Kind { Empty, Block, VarDecl, Assign, ExprStmt, If, While, For, Return };
    Kind kind = Kind::Empty;
    int line = 1;
    int col = 1;
    std::string varName;
    Expr expr;
    std::vector<Stmt> body;
    std::vector<Stmt> elseBody;
    std::unique_ptr<Stmt> initStmt;
    std::unique_ptr<Stmt> stepStmt;
};

struct FuncDecl {
    std::string name;
    int line = 1;
    std::vector<std::string> params;
    std::vector<Stmt> body;
};

struct Program {
    std::vector<Stmt> globals;
    std::vector<FuncDecl> functions;
};

class Parser {
public:
    Parser(const std::vector<Token>& toks, const std::string& file, std::vector<Diagnostic>& diags)
        : toks_(toks), file_(file), diags_(diags) {}

    Program parseProgram() {
        Program prog;
        while (!atEnd()) {
            // Skip qualifiers like const, unsigned, static, volatile
            while (peek().kind == TokKind::Ident && isQualifierOrModifier(peek().text)) {
                advance();
            }
            if (atEnd()) break;
            if (!isTypeKeyword(peek().text)) {
                err(peek(), "Expected top-level declaration or function definition, found '" + peek().text + "'");
                synchronizeTopLevel();
                continue;
            }
            advance(); // type
            while (peek().kind == TokKind::Star || peek().kind == TokKind::Amp) advance();
            if (peek().kind != TokKind::Ident) {
                err(peek(), "Expected identifier after type");
                synchronizeTopLevel();
                continue;
            }
            Token nameTok = advance();
            if (peek().kind == TokKind::LParen) {
                FuncDecl fn;
                fn.name = nameTok.text;
                fn.line = nameTok.line;
                advance(); // (
                if (peek().kind != TokKind::RParen) {
                    while (!atEnd()) {
                        while (peek().kind == TokKind::Ident && isQualifierOrModifier(peek().text)) advance();
                        if (peek().kind == TokKind::Ident && isTypeKeyword(peek().text)) advance();
                        while (peek().kind == TokKind::Star || peek().kind == TokKind::Amp) advance();
                        if (peek().kind == TokKind::Ident) {
                            fn.params.push_back(advance().text);
                        }
                        if (peek().kind == TokKind::Comma) advance();
                        else break;
                    }
                }
                expect(TokKind::RParen, "Expected ')' after parameter list");
                if (peek().kind == TokKind::Semi) {
                    advance(); // forward prototype declaration
                } else {
                    expect(TokKind::LBrace, "Expected '{' to begin function body");
                    fn.body = parseBlockBody();
                    prog.functions.push_back(std::move(fn));
                }
            } else {
                Stmt g;
                g.kind = Stmt::Kind::VarDecl;
                g.line = nameTok.line;
                g.col = nameTok.col;
                g.varName = nameTok.text;
                if (peek().kind == TokKind::Eq) {
                    advance();
                    g.expr = parseExpr();
                } else {
                    g.expr.kind = Expr::Kind::Num;
                    g.expr.numVal = 0;
                }
                expect(TokKind::Semi, "Expected ';' after global variable declaration");
                prog.globals.push_back(std::move(g));
            }
        }
        return prog;
    }

private:
    const std::vector<Token>& toks_;
    std::string file_;
    std::vector<Diagnostic>& diags_;
    size_t pos_ = 0;

    const Token& peek(size_t offset = 0) const {
        if (pos_ + offset >= toks_.size()) return toks_.back();
        return toks_[pos_ + offset];
    }
    const Token& advance() {
        const Token& t = peek();
        if (pos_ + 1 < toks_.size()) ++pos_;
        return t;
    }
    bool atEnd() const { return peek().kind == TokKind::Eof; }

    void err(const Token& t, const std::string& msg) {
        if (diags_.size() < 40) {
            diags_.push_back({file_, t.line, t.col, "error", msg});
        }
    }

    bool expect(TokKind k, const std::string& msg) {
        if (peek().kind == k) { advance(); return true; }
        err(peek(), msg + " before '" + peek().text + "'");
        return false;
    }

    static bool isQualifierOrModifier(const std::string& s) {
        return s == "const" || s == "static" || s == "volatile" || s == "inline" ||
               s == "unsigned" || s == "signed" || s == "extern" || s == "constexpr";
    }

    static bool isTypeKeyword(const std::string& s) {
        return s == "void" || s == "int" || s == "long" || s == "short" || s == "char" ||
               s == "bool" || s == "boolean" || s == "byte" || s == "word" ||
               s == "uint8_t" || s == "int8_t" || s == "uint16_t" || s == "int16_t" ||
               s == "uint32_t" || s == "int32_t" || s == "size_t" || s == "float" || s == "double";
    }

    void synchronizeTopLevel() {
        while (!atEnd() && peek().kind != TokKind::Semi && peek().kind != TokKind::RBrace) advance();
        if (!atEnd()) advance();
    }

    std::vector<Stmt> parseBlockBody() {
        std::vector<Stmt> list;
        while (!atEnd() && peek().kind != TokKind::RBrace) {
            list.push_back(parseStmt());
        }
        expect(TokKind::RBrace, "Expected '}' at end of block");
        return list;
    }

    Stmt parseStmt() {
        if (peek().kind == TokKind::Semi) { advance(); return {}; }
        if (peek().kind == TokKind::LBrace) {
            Stmt b;
            b.kind = Stmt::Kind::Block;
            b.line = peek().line;
            advance();
            b.body = parseBlockBody();
            return b;
        }
        if (peek().kind == TokKind::Ident && peek().text == "if") {
            Stmt s; s.kind = Stmt::Kind::If; s.line = peek().line; advance();
            expect(TokKind::LParen, "Expected '(' after 'if'");
            s.expr = parseExpr();
            expect(TokKind::RParen, "Expected ')' after 'if' condition");
            if (peek().kind == TokKind::LBrace) { advance(); s.body = parseBlockBody(); }
            else s.body.push_back(parseStmt());
            if (peek().kind == TokKind::Ident && peek().text == "else") {
                advance();
                if (peek().kind == TokKind::LBrace) { advance(); s.elseBody = parseBlockBody(); }
                else s.elseBody.push_back(parseStmt());
            }
            return s;
        }
        if (peek().kind == TokKind::Ident && peek().text == "while") {
            Stmt s; s.kind = Stmt::Kind::While; s.line = peek().line; advance();
            expect(TokKind::LParen, "Expected '(' after 'while'");
            s.expr = parseExpr();
            expect(TokKind::RParen, "Expected ')' after 'while' condition");
            if (peek().kind == TokKind::LBrace) { advance(); s.body = parseBlockBody(); }
            else s.body.push_back(parseStmt());
            return s;
        }
        if (peek().kind == TokKind::Ident && peek().text == "for") {
            Stmt s; s.kind = Stmt::Kind::For; s.line = peek().line; advance();
            expect(TokKind::LParen, "Expected '(' after 'for'");
            if (peek().kind != TokKind::Semi) {
                s.initStmt = std::make_unique<Stmt>(parseStmtNoSemiOrWithSemi(true));
            } else {
                advance();
            }
            if (peek().kind != TokKind::Semi) s.expr = parseExpr();
            else { s.expr.kind = Expr::Kind::Num; s.expr.numVal = 1; }
            expect(TokKind::Semi, "Expected ';' after 'for' condition");
            if (peek().kind != TokKind::RParen) {
                s.stepStmt = std::make_unique<Stmt>(parseStmtNoSemiOrWithSemi(false));
            }
            expect(TokKind::RParen, "Expected ')' after 'for' step");
            if (peek().kind == TokKind::LBrace) { advance(); s.body = parseBlockBody(); }
            else s.body.push_back(parseStmt());
            return s;
        }
        if (peek().kind == TokKind::Ident && peek().text == "return") {
            Stmt s; s.kind = Stmt::Kind::Return; s.line = peek().line; advance();
            if (peek().kind != TokKind::Semi) s.expr = parseExpr();
            expect(TokKind::Semi, "Expected ';' after return");
            return s;
        }
        return parseStmtNoSemiOrWithSemi(true);
    }

    Stmt parseStmtNoSemiOrWithSemi(bool expectSemi) {
        while (peek().kind == TokKind::Ident && isQualifierOrModifier(peek().text)) advance();
        if (peek().kind == TokKind::Ident && isTypeKeyword(peek().text)) {
            advance();
            Stmt s;
            s.kind = Stmt::Kind::VarDecl;
            if (peek().kind != TokKind::Ident) {
                err(peek(), "Expected variable name");
                if (expectSemi) expect(TokKind::Semi, "Expected ';'");
                return s;
            }
            Token nm = advance();
            s.line = nm.line; s.col = nm.col; s.varName = nm.text;
            if (peek().kind == TokKind::Eq) {
                advance();
                s.expr = parseExpr();
            } else {
                s.expr.kind = Expr::Kind::Num;
                s.expr.numVal = 0;
            }
            if (expectSemi) expect(TokKind::Semi, "Expected ';' after variable declaration");
            return s;
        }
        if (peek().kind == TokKind::Ident && peek(1).kind == TokKind::Eq) {
            Token nm = advance();
            advance(); // =
            Stmt s;
            s.kind = Stmt::Kind::Assign;
            s.line = nm.line; s.col = nm.col; s.varName = nm.text;
            s.expr = parseExpr();
            if (expectSemi) expect(TokKind::Semi, "Expected ';' after assignment");
            return s;
        }
        if (peek().kind == TokKind::Ident && (peek(1).kind == TokKind::PlusPlus || peek(1).kind == TokKind::MinusMinus)) {
            Token nm = advance();
            Token op = advance();
            Stmt s;
            s.kind = Stmt::Kind::Assign;
            s.line = nm.line; s.col = nm.col; s.varName = nm.text;
            Expr lhs{Expr::Kind::Var, 0, nm.text, "", {}, {}};
            Expr one{Expr::Kind::Num, 1, "", "", {}, {}};
            s.expr = {Expr::Kind::Binary, 0, "", (op.kind == TokKind::PlusPlus) ? "+" : "-", {}, {lhs, one}};
            if (expectSemi) expect(TokKind::Semi, "Expected ';'");
            return s;
        }
        Stmt s;
        s.kind = Stmt::Kind::ExprStmt;
        s.line = peek().line; s.col = peek().col;
        s.expr = parseExpr();
        if (expectSemi) expect(TokKind::Semi, "Expected ';' after expression");
        return s;
    }

    Expr parseExpr() { return parseLogicalOr(); }

    Expr parseLogicalOr() {
        Expr left = parseLogicalAnd();
        while (peek().kind == TokKind::PipePipe) {
            std::string op = advance().text;
            Expr r = parseLogicalAnd();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseLogicalAnd() {
        Expr left = parseBitOr();
        while (peek().kind == TokKind::AmpAmp) {
            std::string op = advance().text;
            Expr r = parseBitOr();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseBitOr() {
        Expr left = parseBitXor();
        while (peek().kind == TokKind::Pipe) {
            std::string op = advance().text;
            Expr r = parseBitXor();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseBitXor() {
        Expr left = parseBitAnd();
        while (peek().kind == TokKind::Caret) {
            std::string op = advance().text;
            Expr r = parseBitAnd();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseBitAnd() {
        Expr left = parseEquality();
        while (peek().kind == TokKind::Amp) {
            std::string op = advance().text;
            Expr r = parseEquality();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseEquality() {
        Expr left = parseRelational();
        while (peek().kind == TokKind::EqEq || peek().kind == TokKind::BangEq) {
            std::string op = advance().text;
            Expr r = parseRelational();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseRelational() {
        Expr left = parseShift();
        while (peek().kind == TokKind::Lt || peek().kind == TokKind::Le ||
               peek().kind == TokKind::Gt || peek().kind == TokKind::Ge) {
            std::string op = advance().text;
            Expr r = parseShift();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseShift() {
        Expr left = parseAdd();
        while (peek().kind == TokKind::Shl || peek().kind == TokKind::Shr) {
            std::string op = advance().text;
            Expr r = parseAdd();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseAdd() {
        Expr left = parseMul();
        while (peek().kind == TokKind::Plus || peek().kind == TokKind::Minus) {
            std::string op = advance().text;
            Expr r = parseMul();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseMul() {
        Expr left = parseUnary();
        while (peek().kind == TokKind::Star || peek().kind == TokKind::Slash || peek().kind == TokKind::Percent) {
            std::string op = advance().text;
            Expr r = parseUnary();
            left = {Expr::Kind::Binary, 0, "", op, {}, {left, r}};
        }
        return left;
    }
    Expr parseUnary() {
        if (peek().kind == TokKind::Minus || peek().kind == TokKind::Bang || peek().kind == TokKind::Tilde) {
            std::string op = advance().text;
            Expr e = parseUnary();
            return {Expr::Kind::Unary, 0, "", op, {}, {e}};
        }
        return parsePrimary();
    }
    Expr parsePrimary() {
        if (peek().kind == TokKind::Number) {
            Token t = advance();
            return {Expr::Kind::Num, t.numVal, "", "", {}, {}};
        }
        if (peek().kind == TokKind::StringLit) {
            Token t = advance();
            return {Expr::Kind::StringLit, 0, t.text, "", {}, {}};
        }
        if (peek().kind == TokKind::LParen) {
            advance();
            Expr inner = parseExpr();
            expect(TokKind::RParen, "Expected ')'");
            return inner;
        }
        if (peek().kind == TokKind::Ident) {
            std::string name = advance().text;
            while (peek().kind == TokKind::Dot && peek(1).kind == TokKind::Ident) {
                advance();
                name += "." + advance().text;
            }
            if (peek().kind == TokKind::LParen) {
                advance();
                Expr call;
                call.kind = Expr::Kind::Call;
                call.name = name;
                if (peek().kind != TokKind::RParen) {
                    while (!atEnd()) {
                        call.args.push_back(parseExpr());
                        if (peek().kind == TokKind::Comma) advance();
                        else break;
                    }
                }
                expect(TokKind::RParen, "Expected ')' after function arguments");
                return call;
            }
            return {Expr::Kind::Var, 0, name, "", {}, {}};
        }
        err(peek(), "Expected expression, found '" + peek().text + "'");
        advance();
        return {Expr::Kind::Num, 0, "", "", {}, {}};
    }
};

// -----------------------------------------------------------------------------
// Intel HEX & UF2 Formatters
// -----------------------------------------------------------------------------

static std::string toHexByte(uint8_t b) {
    char buf[4];
    std::snprintf(buf, sizeof(buf), "%02X", b);
    return buf;
}

static std::string emitIntelHex(const std::vector<uint8_t>& bin) {
    std::ostringstream out;
    uint16_t currentHighAddr = 0;
    for (size_t offset = 0; offset < bin.size(); offset += 16) {
        uint16_t high = static_cast<uint16_t>(offset >> 16);
        if (high != currentHighAddr) {
            currentHighAddr = high;
            uint8_t h1 = static_cast<uint8_t>((high >> 8) & 0xFF);
            uint8_t h0 = static_cast<uint8_t>(high & 0xFF);
            uint8_t csum = static_cast<uint8_t>(-(2 + 0 + 0 + 4 + h1 + h0));
            out << ":02000004" << toHexByte(h1) << toHexByte(h0) << toHexByte(csum) << "\r\n";
        }
        size_t chunk = std::min<size_t>(16, bin.size() - offset);
        uint16_t lowAddr = static_cast<uint16_t>(offset & 0xFFFF);
        uint8_t aHi = static_cast<uint8_t>((lowAddr >> 8) & 0xFF);
        uint8_t aLo = static_cast<uint8_t>(lowAddr & 0xFF);
        uint8_t sum = static_cast<uint8_t>(chunk + aHi + aLo + 0);
        out << ":" << toHexByte(static_cast<uint8_t>(chunk)) << toHexByte(aHi) << toHexByte(aLo) << "00";
        for (size_t j = 0; j < chunk; ++j) {
            uint8_t v = bin[offset + j];
            sum = static_cast<uint8_t>(sum + v);
            out << toHexByte(v);
        }
        uint8_t csum = static_cast<uint8_t>(-sum);
        out << toHexByte(csum) << "\r\n";
    }
    out << ":00000001FF\r\n";
    return out.str();
}

static std::vector<uint8_t> buildUf2(const std::vector<uint8_t>& bin, uint32_t baseAddr, uint32_t familyId) {
    constexpr size_t kPayloadPerBlock = 256;
    uint32_t numBlocks = static_cast<uint32_t>((bin.size() + kPayloadPerBlock - 1) / kPayloadPerBlock);
    if (numBlocks == 0) numBlocks = 1;
    std::vector<uint8_t> uf2(numBlocks * 512, 0);

    auto put32 = [](uint8_t* p, uint32_t v) {
        p[0] = v & 0xFF;
        p[1] = (v >> 8) & 0xFF;
        p[2] = (v >> 16) & 0xFF;
        p[3] = (v >> 24) & 0xFF;
    };

    for (uint32_t b = 0; b < numBlocks; ++b) {
        uint8_t* blk = uf2.data() + b * 512;
        put32(blk + 0, 0x0A324655u);
        put32(blk + 4, 0x9E5D5157u);
        put32(blk + 8, 0x00002000u); // FamilyID present
        put32(blk + 12, baseAddr + b * static_cast<uint32_t>(kPayloadPerBlock));
        put32(blk + 16, static_cast<uint32_t>(kPayloadPerBlock));
        put32(blk + 20, b);
        put32(blk + 24, numBlocks);
        put32(blk + 28, familyId);
        size_t off = b * kPayloadPerBlock;
        size_t avail = (off < bin.size()) ? std::min(kPayloadPerBlock, bin.size() - off) : 0;
        if (avail > 0) std::memcpy(blk + 32, bin.data() + off, avail);
        put32(blk + 508, 0x0AB16F30u);
    }
    return uf2;
}

// -----------------------------------------------------------------------------
// AVR (ATmega328P / ATmega2560) Machine Code Generator
// -----------------------------------------------------------------------------

struct AvrTarget {
    std::string mcu;
    uint32_t fCpu = 16000000u;
    uint16_t ramStart = 0x0100;
    uint16_t ramEnd = 0x08FF;
    size_t vectorCount = 26;
};

static AvrTarget getAvrTarget(const std::string& mcu) {
    if (mcu == "atmega2560") return {"atmega2560", 16000000u, 0x0200, 0x21FF, 57};
    if (mcu == "atmega32u4") return {"atmega32u4", 16000000u, 0x0100, 0x0AFF, 43};
    return {"atmega328p", 16000000u, 0x0100, 0x08FF, 26};
}

class AvrEmitter {
public:
    explicit AvrEmitter(const AvrTarget& tgt, std::vector<Diagnostic>& diags, const std::string& file)
        : tgt_(tgt), diags_(diags), file_(file) {}

    bool generate(const Program& prog, std::vector<uint8_t>& outBin, size_t& outDataBytes) {
        // Reserve interrupt vector table (2 words per vector for JMP)
        words_.assign(tgt_.vectorCount * 2, 0);
        // Fill unused vectors with JMP 0x0000 (reset)
        for (size_t i = 0; i < tgt_.vectorCount; ++i) {
            words_[i * 2] = 0x940C;
            words_[i * 2 + 1] = 0x0000;
        }

        // Start of .text after vector table
        uint16_t resetStart = static_cast<uint16_t>(words_.size());
        words_[0] = 0x940C;
        words_[1] = resetStart;

        // __reset: CLI, init SREG=0, SPH/SPL=RAMEND
        emit(0x94F8); // CLI
        emit(0x2411); // EOR r1, r1 (r1 = 0 convention)
        emit(outw(0x3F, 1)); // OUT SREG, r1
        emit(ldi(16, static_cast<uint8_t>(tgt_.ramEnd & 0xFF)));
        emit(outw(0x3D, 16)); // OUT SPL, r16
        emit(ldi(16, static_cast<uint8_t>((tgt_.ramEnd >> 8) & 0xFF)));
        emit(outw(0x3E, 16)); // OUT SPH, r16

        // Initialize globals into SRAM starting at ramStart
        for (const auto& g : prog.globals) {
            uint16_t addr = allocVar(g.varName);
            emitExpr(g.expr); // value in r25:r24
            emit(sts(addr, 24));
            emit(sts(static_cast<uint16_t>(addr + 1), 25));
        }

        const FuncDecl* setupFn = findFunc(prog, "setup");
        const FuncDecl* loopFn = findFunc(prog, "loop");
        const FuncDecl* mainFn = findFunc(prog, "main");
        if (!setupFn && !loopFn && !mainFn) {
            diags_.push_back({file_, 1, 1, "error", "Undefined reference to setup()/loop() or main()"});
            return false;
        }

        // Jump over helper subroutines if we call them, or emit main flow then subroutines
        size_t setupCallPatch = emitPlaceholder();
        size_t loopCallPatch = emitPlaceholder();
        uint16_t loopJumpWord = static_cast<uint16_t>(loopCallPatch);
        emit(rjmp(static_cast<int>(loopJumpWord) - static_cast<int>(words_.size() + 1)));

        // Emit __delay_ms(r25:r24 ms): real ATmega 16 MHz 1 ms inner loop
        uint16_t delayMsAddr = pc();
        emitDelayMsSubroutine(tgt_.fCpu);

        // Emit __serial_init / __serial_tx subroutines (UART0 at 0xC0..0xC6)
        uint16_t serialInitAddr = pc();
        emitSerialInitSubroutine(tgt_.fCpu);
        uint16_t serialTxAddr = pc();
        emitSerialTxSubroutine();
        uint16_t serialPrintlnAddr = pc();
        emitSerialPrintlnSubroutine(serialTxAddr);

        // User helper functions first
        for (const auto& fn : prog.functions) {
            if (fn.name == "setup" || fn.name == "loop") continue;
            funcAddrs_[fn.name] = pc();
            for (const auto& s : fn.body) emitStmt(s, delayMsAddr, serialInitAddr, serialTxAddr, serialPrintlnAddr);
            emit(0x9508); // RET
        }

        uint16_t setupAddr = pc();
        if (setupFn) {
            for (const auto& s : setupFn->body) emitStmt(s, delayMsAddr, serialInitAddr, serialTxAddr, serialPrintlnAddr);
        } else if (mainFn) {
            // If user wrote pure C main(), setup = NOP and loop = main() body
        }
        emit(0x9508); // RET

        uint16_t loopAddr = pc();
        if (loopFn) {
            for (const auto& s : loopFn->body) emitStmt(s, delayMsAddr, serialInitAddr, serialTxAddr, serialPrintlnAddr);
        }
        emit(0x9508); // RET

        words_[setupCallPatch] = rcall(static_cast<int>(setupAddr) - static_cast<int>(setupCallPatch + 1));
        words_[loopCallPatch] = rcall(static_cast<int>(loopAddr) - static_cast<int>(loopCallPatch + 1));

        outDataBytes = nextRamOffset_ - tgt_.ramStart;
        outBin.reserve(words_.size() * 2 + rodata_.size());
        for (uint16_t w : words_) {
            outBin.push_back(static_cast<uint8_t>(w & 0xFF));
            outBin.push_back(static_cast<uint8_t>((w >> 8) & 0xFF));
        }
        return diags_.empty();
    }

private:
    AvrTarget tgt_;
    std::vector<Diagnostic>& diags_;
    std::string file_;
    std::vector<uint16_t> words_;
    std::vector<uint8_t> rodata_;
    std::map<std::string, uint16_t> vars_;
    std::map<std::string, uint16_t> funcAddrs_;
    uint16_t nextRamOffset_ = tgt_.ramStart;

    uint16_t pc() const { return static_cast<uint16_t>(words_.size()); }
    void emit(uint16_t w) { words_.push_back(w); }
    size_t emitPlaceholder() { words_.push_back(0x0000); return words_.size() - 1; }

    uint16_t allocVar(const std::string& name) {
        auto it = vars_.find(name);
        if (it != vars_.end()) return it->second;
        uint16_t addr = nextRamOffset_;
        vars_[name] = addr;
        nextRamOffset_ += 2;
        return addr;
    }

    static const FuncDecl* findFunc(const Program& p, const std::string& name) {
        for (const auto& f : p.functions) if (f.name == name) return &f;
        return nullptr;
    }

    // AVR instruction helpers
    static uint16_t ldi(int rd, uint8_t k) {
        return static_cast<uint16_t>(0xE000 | ((k & 0xF0) << 4) | (((rd - 16) & 0x0F) << 4) | (k & 0x0F));
    }
    static uint16_t outw(uint8_t io, int rr) {
        return static_cast<uint16_t>(0xB800 | ((io & 0x30) << 5) | ((rr & 0x1F) << 4) | (io & 0x0F));
    }
    static uint16_t inw(int rd, uint8_t io) {
        return static_cast<uint16_t>(0xB000 | ((io & 0x30) << 5) | ((rd & 0x1F) << 4) | (io & 0x0F));
    }
    static uint16_t sbi(uint8_t io, uint8_t bit) {
        return static_cast<uint16_t>(0x9A00 | ((io & 0x1F) << 3) | (bit & 7));
    }
    static uint16_t cbi(uint8_t io, uint8_t bit) {
        return static_cast<uint16_t>(0x9800 | ((io & 0x1F) << 3) | (bit & 7));
    }
    static uint16_t addw(int rd, int rr) {
        return static_cast<uint16_t>(0x0C00 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t adcw(int rd, int rr) {
        return static_cast<uint16_t>(0x1C00 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t subw(int rd, int rr) {
        return static_cast<uint16_t>(0x1800 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t sbcw(int rd, int rr) {
        return static_cast<uint16_t>(0x0800 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t andw(int rd, int rr) {
        return static_cast<uint16_t>(0x2000 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t orw(int rd, int rr) {
        return static_cast<uint16_t>(0x2800 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t eorw(int rd, int rr) {
        return static_cast<uint16_t>(0x2400 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t cpw(int rd, int rr) {
        return static_cast<uint16_t>(0x1400 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t cpcw(int rd, int rr) {
        return static_cast<uint16_t>(0x0400 | ((rr & 0x10) << 5) | ((rd & 0x1F) << 4) | (rr & 0x0F));
    }
    static uint16_t cpi(int rd, uint8_t k) {
        return static_cast<uint16_t>(0x3000 | ((k & 0xF0) << 4) | (((rd - 16) & 0x0F) << 4) | (k & 0x0F));
    }
    static uint16_t sbiw(int rd, uint8_t k) {
        uint8_t d = static_cast<uint8_t>((rd - 24) / 2);
        return static_cast<uint16_t>(0x9700 | ((k & 0x30) << 2) | ((d & 3) << 4) | (k & 0x0F));
    }
    static uint16_t push(int rr) { return static_cast<uint16_t>(0x920F | ((rr & 0x1F) << 4)); }
    static uint16_t pop(int rd) { return static_cast<uint16_t>(0x900F | ((rd & 0x1F) << 4)); }
    static uint16_t rjmp(int rel) { return static_cast<uint16_t>(0xC000 | (rel & 0x0FFF)); }
    static uint16_t rcall(int rel) { return static_cast<uint16_t>(0xD000 | (rel & 0x0FFF)); }
    static uint16_t brne(int rel) { return static_cast<uint16_t>(0xF401 | ((rel & 0x7F) << 3)); }
    static uint16_t breq(int rel) { return static_cast<uint16_t>(0xF001 | ((rel & 0x7F) << 3)); }
    static uint16_t sbrs(int rr, int bit) { return static_cast<uint16_t>(0xFE00 | ((rr & 0x1F) << 4) | (bit & 7)); }
    uint16_t sts(uint16_t addr, int rr) {
        emit(static_cast<uint16_t>(0x9200 | ((rr & 0x1F) << 4)));
        return addr;
    }
    uint16_t lds(int rd, uint16_t addr) {
        emit(static_cast<uint16_t>(0x9000 | ((rd & 0x1F) << 4)));
        return addr;
    }

    static bool mapArduinoPin(int pin, uint8_t& ddrIo, uint8_t& portIo, uint8_t& pinIo, uint8_t& bit) {
        if (pin >= 0 && pin <= 7) { ddrIo = 0x0A; portIo = 0x0B; pinIo = 0x09; bit = static_cast<uint8_t>(pin); return true; }
        if (pin >= 8 && pin <= 13) { ddrIo = 0x04; portIo = 0x05; pinIo = 0x03; bit = static_cast<uint8_t>(pin - 8); return true; }
        if (pin >= 14 && pin <= 19) { ddrIo = 0x07; portIo = 0x08; pinIo = 0x06; bit = static_cast<uint8_t>(pin - 14); return true; }
        return false;
    }

    void emitDelayMsSubroutine(uint32_t fCpu) {
        // Entry: r25:r24 = ms count. Return when 0.
        // Inner loop: ~ (fCpu / 4000) iterations of SBIW r26,1 (2 cyc) + BRNE (2 cyc) = 4 cyc/iter
        uint16_t inner = static_cast<uint16_t>(std::clamp<uint32_t>(fCpu / 4000u, 1u, 65000u));
        size_t outerCheck = pc();
        emit(cpi(24, 0));
        // if r24 != 0 skip r25 check -> inner loop
        size_t br1 = emitPlaceholder();
        emit(cpi(25, 0));
        size_t brDone = emitPlaceholder();
        // __ms_inner:
        uint16_t innerEntry = pc();
        emit(ldi(26, static_cast<uint8_t>(inner & 0xFF)));
        emit(ldi(27, static_cast<uint8_t>((inner >> 8) & 0xFF)));
        emit(sbiw(26, 1));
        emit(brne(-2));
        emit(sbiw(24, 1));
        emit(rjmp(static_cast<int>(outerCheck) - static_cast<int>(pc() + 1)));
        uint16_t retPos = pc();
        emit(0x9508); // RET
        words_[br1] = brne(static_cast<int>(innerEntry) - static_cast<int>(br1 + 1));
        words_[brDone] = breq(static_cast<int>(retPos) - static_cast<int>(brDone + 1));
    }

    void emitSerialInitSubroutine(uint32_t fCpu) {
        // UBRR0 = (fCpu / (16 * 115200)) - 1 -> for 16MHz ~8 (115200) or 103 (9600)
        // r25:r24 passed as ubrr precomputed or use default 103 for 9600 if 0
        uint16_t defaultUbrr = static_cast<uint16_t>((fCpu / (16u * 9600u)) - 1u);
        emit(ldi(16, static_cast<uint8_t>(defaultUbrr & 0xFF)));
        emit(sts(0x00C4, 16)); // UBRR0L
        emit(ldi(16, static_cast<uint8_t>(defaultUbrr >> 8)));
        emit(sts(0x00C5, 16)); // UBRR0H
        emit(ldi(16, 0x18));   // RXEN0 | TXEN0
        emit(sts(0x00C1, 16)); // UCSR0B
        emit(ldi(16, 0x06));   // 8N1
        emit(sts(0x00C2, 16)); // UCSR0C
        emit(0x9508);          // RET
    }

    void emitSerialTxSubroutine() {
        // r24 = byte to transmit
        uint16_t waitLoop = pc();
        emit(lds(16, 0x00C0)); // UCSR0A
        emit(sbrs(16, 5));     // UDRE0 (bit 5)
        emit(rjmp(static_cast<int>(waitLoop) - static_cast<int>(pc() + 1)));
        emit(sts(0x00C6, 24)); // UDR0
        emit(0x9508);
    }

    void emitSerialPrintlnSubroutine(uint16_t txAddr) {
        // Sends r24 byte + '\r' + '\n'
        emit(rcall(static_cast<int>(txAddr) - static_cast<int>(pc() + 1)));
        emit(ldi(24, '\r'));
        emit(rcall(static_cast<int>(txAddr) - static_cast<int>(pc() + 1)));
        emit(ldi(24, '\n'));
        emit(rcall(static_cast<int>(txAddr) - static_cast<int>(pc() + 1)));
        emit(0x9508);
    }

    void emitLoadConst16(int regLo, int regHi, uint16_t val) {
        emit(ldi(regLo, static_cast<uint8_t>(val & 0xFF)));
        emit(ldi(regHi, static_cast<uint8_t>((val >> 8) & 0xFF)));
    }

    // Evaluates expression leaving 16-bit result in r25:r24
    void emitExpr(const Expr& e, uint16_t delayMsAddr = 0, uint16_t serInit = 0, uint16_t serTx = 0, uint16_t serLn = 0) {
        switch (e.kind) {
            case Expr::Kind::Num:
                emitLoadConst16(24, 25, static_cast<uint16_t>(e.numVal & 0xFFFF));
                break;
            case Expr::Kind::StringLit:
                emitLoadConst16(24, 25, static_cast<uint16_t>(e.name.empty() ? 0 : static_cast<unsigned char>(e.name[0])));
                break;
            case Expr::Kind::Var: {
                if (e.name == "LED_BUILTIN") {
                    emitLoadConst16(24, 25, 13);
                    break;
                }
                auto it = vars_.find(e.name);
                if (it == vars_.end()) {
                    diags_.push_back({file_, 1, 1, "error", "'" + e.name + "' was not declared in this scope"});
                    emitLoadConst16(24, 25, 0);
                } else {
                    emit(lds(24, it->second));
                    emit(lds(25, static_cast<uint16_t>(it->second + 1)));
                }
                break;
            }
            case Expr::Kind::Unary: {
                emitExpr(e.children[0], delayMsAddr, serInit, serTx, serLn);
                if (e.op == "-") {
                    // 16-bit two's complement of r25:r24: COM r25; COM r24; ADIW r24, 1
                    emit(0x9590); // COM r25
                    emit(0x9580); // COM r24
                    emit(0x9601); // ADIW r24, 1
                } else if (e.op == "~") {
                    emit(0x9580); // COM r24
                    emit(0x9590); // COM r25
                } else if (e.op == "!") {
                    emit(orw(24, 25));
                    emit(ldi(25, 0));
                    size_t brZ = emitPlaceholder();
                    emit(ldi(24, 0));
                    size_t rjEnd = emitPlaceholder();
                    uint16_t setOne = pc();
                    emit(ldi(24, 1));
                    uint16_t end = pc();
                    words_[brZ] = breq(static_cast<int>(setOne) - static_cast<int>(brZ + 1));
                    words_[rjEnd] = rjmp(static_cast<int>(end) - static_cast<int>(rjEnd + 1));
                }
                break;
            }
            case Expr::Kind::Binary: {
                emitExpr(e.children[0], delayMsAddr, serInit, serTx, serLn);
                emit(push(24));
                emit(push(25));
                emitExpr(e.children[1], delayMsAddr, serInit, serTx, serLn);
                // r25:r24 = rhs, stack top -> r23:r22 = lhs
                emit(pop(23));
                emit(pop(22));
                if (e.op == "+") {
                    emit(addw(22, 24));
                    emit(adcw(23, 25));
                    emit(static_cast<uint16_t>(0x2C00 | ((22 & 0x10) << 5) | (24 << 4) | (22 & 0x0F)));
                    emit(static_cast<uint16_t>(0x2C00 | ((23 & 0x10) << 5) | (25 << 4) | (23 & 0x0F)));
                } else if (e.op == "-") {
                    emit(subw(22, 24)); emit(sbcw(23, 25));
                    emit(static_cast<uint16_t>(0x2C00 | ((22 & 0x10) << 5) | (24 << 4) | (22 & 0x0F)));
                    emit(static_cast<uint16_t>(0x2C00 | ((23 & 0x10) << 5) | (25 << 4) | (23 & 0x0F)));
                } else if (e.op == "&") {
                    emit(andw(24, 22)); emit(andw(25, 23));
                } else if (e.op == "|") {
                    emit(orw(24, 22)); emit(orw(25, 23));
                } else if (e.op == "^") {
                    emit(eorw(24, 22)); emit(eorw(25, 23));
                } else if (e.op == "==" || e.op == "!=" || e.op == "<" || e.op == ">") {
                    emit(cpw(22, 24));
                    emit(cpcw(23, 25));
                    size_t brTrue = emitPlaceholder();
                    emitLoadConst16(24, 25, 0);
                    size_t rjEnd = emitPlaceholder();
                    uint16_t tPos = pc();
                    emitLoadConst16(24, 25, 1);
                    uint16_t ePos = pc();
                    int rel = static_cast<int>(tPos) - static_cast<int>(brTrue + 1);
                    if (e.op == "==") words_[brTrue] = breq(rel);
                    else if (e.op == "!=") words_[brTrue] = brne(rel);
                    else if (e.op == "<") words_[brTrue] = static_cast<uint16_t>(0xF004 | ((rel & 0x7F) << 3)); // BRLT
                    else words_[brTrue] = static_cast<uint16_t>(0xF404 | ((rel & 0x7F) << 3)); // BRGE
                    words_[rjEnd] = rjmp(static_cast<int>(ePos) - static_cast<int>(rjEnd + 1));
                }
                break;
            }
            case Expr::Kind::Call: {
                emitCall(e, delayMsAddr, serInit, serTx, serLn);
                break;
            }
        }
    }

    void emitCall(const Expr& e, uint16_t delayMsAddr, uint16_t serInit, uint16_t serTx, uint16_t serLn) {
        if (e.name == "pinMode" && e.args.size() == 2) {
            int pin = evalConstPin(e.args[0]);
            uint8_t ddr = 0, port = 0, pinReg = 0, bit = 0;
            if (pin >= 0 && mapArduinoPin(pin, ddr, port, pinReg, bit) && e.args[1].kind == Expr::Kind::Num) {
                if (e.args[1].numVal == 1) emit(sbi(ddr, bit));
                else {
                    emit(cbi(ddr, bit));
                    if (e.args[1].numVal == 2) emit(sbi(port, bit));
                }
            }
            return;
        }
        if (e.name == "digitalWrite" && e.args.size() == 2) {
            int pin = evalConstPin(e.args[0]);
            uint8_t ddr = 0, port = 0, pinReg = 0, bit = 0;
            if (pin >= 0 && mapArduinoPin(pin, ddr, port, pinReg, bit)) {
                if (e.args[1].kind == Expr::Kind::Num) {
                    emit(e.args[1].numVal != 0 ? sbi(port, bit) : cbi(port, bit));
                } else {
                    emitExpr(e.args[1], delayMsAddr, serInit, serTx, serLn);
                    emit(orw(24, 25));
                    size_t brLow = emitPlaceholder();
                    emit(sbi(port, bit));
                    size_t rjEnd = emitPlaceholder();
                    uint16_t lowPos = pc();
                    emit(cbi(port, bit));
                    uint16_t endPos = pc();
                    words_[brLow] = breq(static_cast<int>(lowPos) - static_cast<int>(brLow + 1));
                    words_[rjEnd] = rjmp(static_cast<int>(endPos) - static_cast<int>(rjEnd + 1));
                }
            }
            return;
        }
        if (e.name == "digitalRead" && e.args.size() == 1) {
            int pin = evalConstPin(e.args[0]);
            uint8_t ddr = 0, port = 0, pinReg = 0, bit = 0;
            emitLoadConst16(24, 25, 0);
            if (pin >= 0 && mapArduinoPin(pin, ddr, port, pinReg, bit)) {
                emit(inw(16, pinReg));
                emit(sbrs(16, bit));
                emit(rjmp(1));
                emit(ldi(24, 1));
            }
            return;
        }
        if (e.name == "delay" && e.args.size() == 1 && delayMsAddr > 0) {
            emitExpr(e.args[0], delayMsAddr, serInit, serTx, serLn);
            emit(rcall(static_cast<int>(delayMsAddr) - static_cast<int>(pc() + 1)));
            return;
        }
        if (e.name == "delayMicroseconds" && e.args.size() == 1) {
            emit(0x0000); emit(0x0000);
            return;
        }
        if (e.name == "Serial.begin" && serInit > 0) {
            if (!e.args.empty()) emitExpr(e.args[0], delayMsAddr, serInit, serTx, serLn);
            emit(rcall(static_cast<int>(serInit) - static_cast<int>(pc() + 1)));
            return;
        }
        if ((e.name == "Serial.print" || e.name == "Serial.write") && e.args.size() == 1 && serTx > 0) {
            if (e.args[0].kind == Expr::Kind::StringLit) {
                for (unsigned char ch : e.args[0].name) {
                    emit(ldi(24, ch));
                    emit(rcall(static_cast<int>(serTx) - static_cast<int>(pc() + 1)));
                }
            } else {
                emitExpr(e.args[0], delayMsAddr, serInit, serTx, serLn);
                emit(rcall(static_cast<int>(serTx) - static_cast<int>(pc() + 1)));
            }
            return;
        }
        if (e.name == "Serial.println" && serLn > 0) {
            if (e.args.size() == 1 && e.args[0].kind == Expr::Kind::StringLit) {
                for (unsigned char ch : e.args[0].name) {
                    emit(ldi(24, ch));
                    emit(rcall(static_cast<int>(serTx) - static_cast<int>(pc() + 1)));
                }
                emit(ldi(24, '\r'));
                emit(rcall(static_cast<int>(serTx) - static_cast<int>(pc() + 1)));
                emit(ldi(24, '\n'));
                emit(rcall(static_cast<int>(serTx) - static_cast<int>(pc() + 1)));
            } else if (!e.args.empty()) {
                emitExpr(e.args[0], delayMsAddr, serInit, serTx, serLn);
                emit(rcall(static_cast<int>(serLn) - static_cast<int>(pc() + 1)));
            }
            return;
        }

        auto fit = funcAddrs_.find(e.name);
        if (fit != funcAddrs_.end()) {
            emit(rcall(static_cast<int>(fit->second) - static_cast<int>(pc() + 1)));
            return;
        }
        diags_.push_back({file_, 1, 1, "error", "Undefined function '" + e.name + "'"});
    }

    static int evalConstPin(const Expr& e) {
        if (e.kind == Expr::Kind::Num) return static_cast<int>(e.numVal);
        if (e.kind == Expr::Kind::Var && e.name == "LED_BUILTIN") return 13;
        return 13;
    }

    void emitStmt(const Stmt& s, uint16_t delayMsAddr, uint16_t serInit, uint16_t serTx, uint16_t serLn) {
        switch (s.kind) {
            case Stmt::Kind::Empty: break;
            case Stmt::Kind::Block:
                for (const auto& c : s.body) emitStmt(c, delayMsAddr, serInit, serTx, serLn);
                break;
            case Stmt::Kind::VarDecl: {
                uint16_t addr = allocVar(s.varName);
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                emit(sts(addr, 24));
                emit(sts(static_cast<uint16_t>(addr + 1), 25));
                break;
            }
            case Stmt::Kind::Assign: {
                uint16_t addr = allocVar(s.varName);
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                emit(sts(addr, 24));
                emit(sts(static_cast<uint16_t>(addr + 1), 25));
                break;
            }
            case Stmt::Kind::ExprStmt:
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                break;
            case Stmt::Kind::If: {
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                emit(orw(24, 25));
                size_t brFalse = emitPlaceholder();
                for (const auto& c : s.body) emitStmt(c, delayMsAddr, serInit, serTx, serLn);
                if (s.elseBody.empty()) {
                    words_[brFalse] = breq(static_cast<int>(pc()) - static_cast<int>(brFalse + 1));
                } else {
                    size_t rjEnd = emitPlaceholder();
                    words_[brFalse] = breq(static_cast<int>(pc()) - static_cast<int>(brFalse + 1));
                    for (const auto& c : s.elseBody) emitStmt(c, delayMsAddr, serInit, serTx, serLn);
                    words_[rjEnd] = rjmp(static_cast<int>(pc()) - static_cast<int>(rjEnd + 1));
                }
                break;
            }
            case Stmt::Kind::While: {
                uint16_t top = pc();
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                emit(orw(24, 25));
                size_t brOut = emitPlaceholder();
                for (const auto& c : s.body) emitStmt(c, delayMsAddr, serInit, serTx, serLn);
                emit(rjmp(static_cast<int>(top) - static_cast<int>(pc() + 1)));
                words_[brOut] = breq(static_cast<int>(pc()) - static_cast<int>(brOut + 1));
                break;
            }
            case Stmt::Kind::For: {
                if (s.initStmt) emitStmt(*s.initStmt, delayMsAddr, serInit, serTx, serLn);
                uint16_t top = pc();
                emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                emit(orw(24, 25));
                size_t brOut = emitPlaceholder();
                for (const auto& c : s.body) emitStmt(c, delayMsAddr, serInit, serTx, serLn);
                if (s.stepStmt) emitStmt(*s.stepStmt, delayMsAddr, serInit, serTx, serLn);
                emit(rjmp(static_cast<int>(top) - static_cast<int>(pc() + 1)));
                words_[brOut] = breq(static_cast<int>(pc()) - static_cast<int>(brOut + 1));
                break;
            }
            case Stmt::Kind::Return:
                if (s.expr.kind != Expr::Kind::Num || s.expr.numVal != 0) {
                    emitExpr(s.expr, delayMsAddr, serInit, serTx, serLn);
                }
                emit(0x9508);
                break;
        }
    }
};

// -----------------------------------------------------------------------------
// RP2040 ARMv6-M Thumb-1 Machine Code Generator (SRAM 0x20000000 UF2-bootable)
// -----------------------------------------------------------------------------

class Rp2040Emitter {
public:
    explicit Rp2040Emitter(std::vector<Diagnostic>& diags, const std::string& file)
        : diags_(diags), file_(file) {}

    bool generate(const Program& prog, std::vector<uint8_t>& outBin) {
        // Vector table (16 words = 64 bytes) at 0x20000000:
        // [0] Initial MSP = 0x20042000
        // [1] Reset_Handler = 0x20000040 | 1
        words_.assign(32, 0); // 64 bytes
        setWord(0, 0x20042000u);
        setWord(1, 0x20000041u);
        for (size_t v = 2; v < 16; ++v) setWord(v, 0x20000041u);

        // Literal pool patches recorded and appended at end
        // Reset handler starts at byte offset 0x40:
        // 1. Deassert RESETS for IO_BANK0 (bit 5) and PADS_BANK0 (bit 8) via 0x4000C000
        emitLoadLit(0, 0x4000C000u); // r0 = RESETS->RESET
        emitLoadLit(1, ~((1u << 5) | (1u << 8)));
        emitHalf(0x6802);            // LDR r2, [r0, #0]
        emitHalf(0x400A);            // ANDS r2, r1
        emitHalf(0x6002);            // STR r2, [r0, #0]

        // Emit setup + loop check
        bool hasSetup = false, hasLoop = false;
        for (const auto& f : prog.functions) {
            if (f.name == "setup") {
                hasSetup = true;
                for (const auto& s : f.body) emitThumbStmt(s);
            }
        }
        uint32_t loopByteOff = static_cast<uint32_t>(words_.size() * 2);
        for (const auto& f : prog.functions) {
            if (f.name == "loop") {
                hasLoop = true;
                for (const auto& s : f.body) emitThumbStmt(s);
            }
        }
        if (!hasSetup && !hasLoop) {
            diags_.push_back({file_, 1, 1, "error", "Undefined reference to setup() or loop()"});
            return false;
        }
        int32_t backRel = (static_cast<int32_t>(loopByteOff) - static_cast<int32_t>(words_.size() * 2 + 4)) / 2;
        emitHalf(static_cast<uint16_t>(0xE000 | (backRel & 0x07FF))); // B loop

        // Pad to 4-byte alignment and emit literal pool
        if (words_.size() % 2 != 0) emitHalf(0x46C0); // NOP
        for (auto& patch : litPatches_) {
            uint32_t litWordAddr = static_cast<uint32_t>(words_.size() * 2);
            uint32_t pcAligned = ((patch.instrHalfIdx * 2 + 4) & ~3u);
            uint32_t imm8 = (litWordAddr - pcAligned) / 4;
            words_[patch.instrHalfIdx] = static_cast<uint16_t>(0x4800 | (patch.reg << 8) | (imm8 & 0xFF));
            words_.push_back(static_cast<uint16_t>(patch.val & 0xFFFF));
            words_.push_back(static_cast<uint16_t>(patch.val >> 16));
        }

        outBin.reserve(words_.size() * 2);
        for (uint16_t hw : words_) {
            outBin.push_back(static_cast<uint8_t>(hw & 0xFF));
            outBin.push_back(static_cast<uint8_t>(hw >> 8));
        }
        return diags_.empty();
    }

private:
    struct LitPatch { size_t instrHalfIdx; int reg; uint32_t val; };
    std::vector<Diagnostic>& diags_;
    std::string file_;
    std::vector<uint16_t> words_;
    std::vector<LitPatch> litPatches_;

    void setWord(size_t wordIdx, uint32_t v) {
        words_[wordIdx * 2] = static_cast<uint16_t>(v & 0xFFFF);
        words_[wordIdx * 2 + 1] = static_cast<uint16_t>(v >> 16);
    }
    void emitHalf(uint16_t hw) { words_.push_back(hw); }
    void emitLoadLit(int reg, uint32_t val) {
        litPatches_.push_back({words_.size(), reg, val});
        emitHalf(0x4800);
    }

    void emitThumbStmt(const Stmt& s) {
        if (s.kind == Stmt::Kind::Block) {
            for (const auto& c : s.body) emitThumbStmt(c);
        } else if (s.kind == Stmt::Kind::ExprStmt && s.expr.kind == Expr::Kind::Call) {
            const auto& e = s.expr;
            if (e.name == "pinMode" && e.args.size() == 2) {
                int pin = (e.args[0].kind == Expr::Kind::Num) ? static_cast<int>(e.args[0].numVal) : 25;
                pin = std::clamp(pin, 0, 29);
                // Set IO_BANK0 GPIO_CTRL funcsel = 5 (SIO): 0x40014004 + pin*8
                emitLoadLit(0, 0x40014004u + static_cast<uint32_t>(pin) * 8u);
                emitHalf(0x2105); // MOVS r1, #5
                emitHalf(0x6001); // STR r1, [r0, #0]
                if (e.args[1].kind == Expr::Kind::Num && e.args[1].numVal == 1) {
                    emitLoadLit(0, 0xD0000024u); // SIO_GPIO_OE_SET
                } else {
                    emitLoadLit(0, 0xD0000028u); // SIO_GPIO_OE_CLR
                }
                emitLoadLit(1, 1u << pin);
                emitHalf(0x6001);
            } else if (e.name == "digitalWrite" && e.args.size() == 2) {
                int pin = (e.args[0].kind == Expr::Kind::Num) ? static_cast<int>(e.args[0].numVal) : 25;
                pin = std::clamp(pin, 0, 29);
                uint32_t regAddr = (e.args[1].numVal != 0) ? 0xD0000014u /* OUT_SET */ : 0xD0000018u /* OUT_CLR */;
                emitLoadLit(0, regAddr);
                emitLoadLit(1, 1u << pin);
                emitHalf(0x6001);
            } else if (e.name == "delay" && e.args.size() == 1) {
                uint32_t ms = static_cast<uint32_t>(std::max<long long>(1, e.args[0].numVal));
                // 125 MHz / ~4 cyc per loop -> ~31250 per ms
                uint32_t iters = ms * 31250u;
                emitLoadLit(2, iters);
                emitHalf(0x3A01); // SUBS r2, #1
                emitHalf(0xD1FD); // BNE -3 (to SUBS r2, #1)
            }
        }
    }
};

} // namespace ardroid_cc

// -----------------------------------------------------------------------------
// CLI Entry Point (Cross-compiled as Android Bionic PIE libardroid_avrcc.so)
// -----------------------------------------------------------------------------

int main(int argc, char** argv) {
    using namespace ardroid_cc;

    std::string target = "avr";
    std::string mcu = "atmega328p";
    std::string outPath;
    std::vector<std::string> inputs;
    std::map<std::string, long long> cliMacros;

    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        if (a == "--version" || a == "-v") {
#if defined(__aarch64__)
            const char* hostArch = "aarch64-linux-android";
#elif defined(__arm__)
            const char* hostArch = "armv7a-linux-androideabi";
#elif defined(__x86_64__)
            const char* hostArch = "x86_64-linux-android";
#else
            const char* hostArch = "host-unknown";
#endif
            std::cout << "ardroid-avrcc 1.0.0 (" << hostArch
                      << " Bionic PIE; pageSize=" << ::getpagesize()
                      << "; targets=avr,rp2040)\n";
            return 0;
        }
        if (a.rfind("--target=", 0) == 0) {
            target = a.substr(9);
        } else if (a.rfind("-mmcu=", 0) == 0) {
            mcu = a.substr(6);
            if (mcu == "rp2040" || mcu == "rp2350") target = "rp2040";
        } else if (a.rfind("-DF_CPU=", 0) == 0) {
            long long f = 0;
            std::string v = a.substr(8);
            if (parseNumberLiteral(v, f) && f > 0) cliMacros["F_CPU"] = f;
        } else if (a.rfind("-D", 0) == 0) {
            std::string def = a.substr(2);
            auto eq = def.find('=');
            if (eq != std::string::npos) {
                long long v = 1;
                parseNumberLiteral(def.substr(eq + 1), v);
                cliMacros[def.substr(0, eq)] = v;
            } else if (!def.empty()) {
                cliMacros[def] = 1;
            }
        } else if (a == "-o" && i + 1 < argc) {
            outPath = argv[++i];
        } else if (a[0] != '-') {
            inputs.push_back(a);
        }
    }

    if (inputs.empty()) {
        std::cerr << "ardroid-avrcc: error: no input files\n";
        return 1;
    }
    if (outPath.empty()) {
        outPath = (target == "rp2040") ? "firmware.uf2" : "firmware.hex";
    }

    std::string combined;
    for (const auto& path : inputs) {
        std::ifstream ifs(path);
        if (!ifs) {
            std::cerr << "ardroid-avrcc: error: cannot open '" << path << "'\n";
            return 1;
        }
        std::ostringstream ss;
        ss << ifs.rdbuf();
        combined += ss.str() + "\n";
    }

    if (target == "rp2040") {
        cliMacros["LED_BUILTIN"] = 25;
    } else {
        cliMacros["LED_BUILTIN"] = 13;
    }

    std::vector<Token> tokens;
    std::vector<Diagnostic> diags;
    std::map<std::string, long long> macros;
    std::string displayFile = inputs.front();
    preprocessAndLex(combined, displayFile, cliMacros, macros, tokens, diags);
    if (!diags.empty()) {
        for (const auto& d : diags) {
            std::cerr << d.file << ":" << d.line << ":" << d.col << ": " << d.severity << ": " << d.message << "\n";
        }
        return 1;
    }

    Parser parser(tokens, displayFile, diags);
    Program prog = parser.parseProgram();
    if (!diags.empty()) {
        for (const auto& d : diags) {
            std::cerr << d.file << ":" << d.line << ":" << d.col << ": " << d.severity << ": " << d.message << "\n";
        }
        return 1;
    }

    if (target == "rp2040") {
        Rp2040Emitter emitter(diags, displayFile);
        std::vector<uint8_t> bin;
        if (!emitter.generate(prog, bin)) {
            for (const auto& d : diags) {
                std::cerr << d.file << ":" << d.line << ":" << d.col << ": " << d.severity << ": " << d.message << "\n";
            }
            return 1;
        }
        uint32_t familyId = (mcu == "rp2350") ? 0xe48bff59u : 0xe48bff56u;
        if (outPath.size() >= 4 && outPath.substr(outPath.size() - 4) == ".bin") {
            std::ofstream ofs(outPath, std::ios::binary);
            ofs.write(reinterpret_cast<const char*>(bin.data()), static_cast<std::streamsize>(bin.size()));
        } else {
            auto uf2 = buildUf2(bin, 0x20000000u, familyId);
            std::ofstream ofs(outPath, std::ios::binary);
            ofs.write(reinterpret_cast<const char*>(uf2.data()), static_cast<std::streamsize>(uf2.size()));
        }
        std::cout << "ardroid-avrcc: RP2040 Thumb-1 codegen OK (" << bin.size() << " bytes text -> " << outPath << ")\n";
    } else {
        AvrTarget avrTgt = getAvrTarget(mcu);
        AvrEmitter emitter(avrTgt, diags, displayFile);
        std::vector<uint8_t> bin;
        size_t dataBytes = 0;
        if (!emitter.generate(prog, bin, dataBytes)) {
            for (const auto& d : diags) {
                std::cerr << d.file << ":" << d.line << ":" << d.col << ": " << d.severity << ": " << d.message << "\n";
            }
            return 1;
        }
        std::string hex = emitIntelHex(bin);
        std::ofstream ofs(outPath);
        ofs << hex;
        std::cout << "ardroid-avrcc: AVR " << mcu << " codegen OK (text=" << bin.size()
                  << " bytes, data=" << dataBytes << " bytes -> " << outPath << ")\n";
    }

    return 0;
}
