#include "QrCodeItem.h"

#include <QPainter>
#include <array>
#include <cstdint>
#include <vector>

namespace {

// Compact ISO 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..10, up to 271 bytes)
struct VersionSpec {
    int version;
    int totalCodewords;
    int ecPerBlock;
    int numBlocks;
    int alignPos[3];
    int alignCount;
};

constexpr VersionSpec kSpecs[] = {
    {1, 26, 7, 1, {0, 0, 0}, 0},
    {2, 44, 10, 1, {6, 18, 0}, 2},
    {3, 70, 15, 1, {6, 22, 0}, 2},
    {4, 100, 20, 1, {6, 26, 0}, 2},
    {5, 134, 26, 1, {6, 30, 0}, 2},
    {6, 172, 18, 2, {6, 34, 0}, 2},
    {7, 196, 20, 2, {6, 22, 38}, 3},
    {8, 242, 24, 2, {6, 24, 42}, 3},
    {9, 292, 30, 2, {6, 26, 46}, 3},
    {10, 346, 18, 4, {6, 28, 50}, 3},
};

uint8_t gfMul(uint8_t x, uint8_t y) {
    uint8_t z = 0;
    for (int i = 7; i >= 0; --i) {
        z = static_cast<uint8_t>((z << 1) ^ ((z >> 7) * 0x1D));
        z ^= static_cast<uint8_t>(((y >> i) & 1) * x);
    }
    return z;
}

std::vector<uint8_t> rsGenerator(int degree) {
    std::vector<uint8_t> g(degree, 0);
    g[degree - 1] = 1;
    uint8_t root = 1;
    for (int i = 0; i < degree; ++i) {
        for (int j = 0; j < degree; ++j) {
            g[j] = gfMul(g[j], root);
            if (j + 1 < degree) {
                g[j] ^= g[j + 1];
            }
        }
        root = gfMul(root, 0x02);
    }
    return g;
}

std::vector<uint8_t> rsRemainder(const std::vector<uint8_t> &data, const std::vector<uint8_t> &gen) {
    std::vector<uint8_t> rem(gen.size(), 0);
    for (uint8_t b : data) {
        uint8_t factor = b ^ rem[0];
        rem.erase(rem.begin());
        rem.push_back(0);
        for (size_t i = 0; i < gen.size(); ++i) {
            rem[i] ^= gfMul(gen[i], factor);
        }
    }
    return rem;
}

struct BitBuf {
    std::vector<uint8_t> bytes;
    int bitLen = 0;
    void appendBits(uint32_t val, int len) {
        for (int i = len - 1; i >= 0; --i) {
            if (bitLen % 8 == 0) bytes.push_back(0);
            if ((val >> i) & 1U) {
                bytes.back() |= static_cast<uint8_t>(1U << (7 - (bitLen % 8)));
            }
            bitLen++;
        }
    }
};

uint32_t computeFormatBits(int mask) {
    // ECC L = 01
    uint32_t data = (0b01U << 3) | static_cast<uint32_t>(mask);
    uint32_t rem = data;
    for (int i = 0; i < 10; ++i) {
        rem = (rem << 1) ^ ((rem >> 9) * 0x537U);
    }
    return ((data << 10) | rem) ^ 0x5412U;
}

uint32_t computeVersionBits(int ver) {
    uint32_t rem = static_cast<uint32_t>(ver);
    for (int i = 0; i < 12; ++i) {
        rem = (rem << 1) ^ ((rem >> 11) * 0x1F25U);
    }
    return (static_cast<uint32_t>(ver) << 12) | rem;
}

bool encodeQr(const QByteArray &raw, int &outSize, std::vector<uint8_t> &outModules) {
    const VersionSpec *spec = nullptr;
    for (const auto &s : kSpecs) {
        int dataCodewords = s.totalCodewords - s.ecPerBlock * s.numBlocks;
        int charCountBits = (s.version <= 9) ? 8 : 16;
        int availBytes = (dataCodewords * 8 - 4 - charCountBits) / 8;
        if (raw.size() <= availBytes) {
            spec = &s;
            break;
        }
    }
    if (!spec) return false;

    int ver = spec->version;
    int size = ver * 4 + 17;
    int dataCap = spec->totalCodewords - spec->ecPerBlock * spec->numBlocks;
    int charCountBits = (ver <= 9) ? 8 : 16;

    BitBuf bb;
    bb.appendBits(0b0100, 4); // Byte mode
    bb.appendBits(static_cast<uint32_t>(raw.size()), charCountBits);
    for (unsigned char c : raw) {
        bb.appendBits(c, 8);
    }
    int term = std::min(4, dataCap * 8 - bb.bitLen);
    bb.appendBits(0, term);
    while (bb.bitLen % 8 != 0) bb.appendBits(0, 1);
    uint8_t pad = 0xEC;
    while (static_cast<int>(bb.bytes.size()) < dataCap) {
        bb.bytes.push_back(pad);
        pad = (pad == 0xEC) ? 0x11 : 0xEC;
    }

    // Split into blocks & append RS EC codewords
    int numBlocks = spec->numBlocks;
    int shortBlockDataLen = dataCap / numBlocks;
    int numLongBlocks = dataCap % numBlocks;
    int numShortBlocks = numBlocks - numLongBlocks;
    auto gen = rsGenerator(spec->ecPerBlock);

    std::vector<std::vector<uint8_t>> dataBlocks(numBlocks);
    std::vector<std::vector<uint8_t>> ecBlocks(numBlocks);
    int offset = 0;
    for (int b = 0; b < numBlocks; ++b) {
        int len = shortBlockDataLen + (b >= numShortBlocks ? 1 : 0);
        dataBlocks[b].assign(bb.bytes.begin() + offset, bb.bytes.begin() + offset + len);
        ecBlocks[b] = rsRemainder(dataBlocks[b], gen);
        offset += len;
    }

    std::vector<uint8_t> codewords;
    codewords.reserve(spec->totalCodewords);
    int maxDataLen = shortBlockDataLen + (numLongBlocks > 0 ? 1 : 0);
    for (int i = 0; i < maxDataLen; ++i) {
        for (int b = 0; b < numBlocks; ++b) {
            if (i < static_cast<int>(dataBlocks[b].size())) {
                codewords.push_back(dataBlocks[b][i]);
            }
        }
    }
    for (int i = 0; i < spec->ecPerBlock; ++i) {
        for (int b = 0; b < numBlocks; ++b) {
            codewords.push_back(ecBlocks[b][i]);
        }
    }

    std::vector<uint8_t> mod(size * size, 0);
    std::vector<uint8_t> isFunc(size * size, 0);
    auto setFunc = [&](int x, int y, bool dark) {
        if (x < 0 || y < 0 || x >= size || y >= size) return;
        mod[y * size + x] = dark ? 1 : 0;
        isFunc[y * size + x] = 1;
    };

    // Timing patterns
    for (int i = 0; i < size; ++i) {
        setFunc(6, i, i % 2 == 0);
        setFunc(i, 6, i % 2 == 0);
    }

    // Finder patterns + separators
    auto drawFinder = [&](int cx, int cy) {
        for (int dy = -4; dy <= 4; ++dy) {
            for (int dx = -4; dx <= 4; ++dx) {
                int dist = std::max(std::abs(dx), std::abs(dy));
                setFunc(cx + dx, cy + dy, dist != 2 && dist != 4);
            }
        }
    };
    drawFinder(3, 3);
    drawFinder(size - 4, 3);
    drawFinder(3, size - 4);

    // Alignment patterns
    for (int i = 0; i < spec->alignCount; ++i) {
        for (int j = 0; j < spec->alignCount; ++j) {
            if ((i == 0 && j == 0) || (i == 0 && j == spec->alignCount - 1) || (i == spec->alignCount - 1 && j == 0)) {
                continue;
            }
            int cx = spec->alignPos[i];
            int cy = spec->alignPos[j];
            for (int dy = -2; dy <= 2; ++dy) {
                for (int dx = -2; dx <= 2; ++dx) {
                    int d = std::max(std::abs(dx), std::abs(dy));
                    setFunc(cx + dx, cy + dy, d != 1);
                }
            }
        }
    }

    // Reserve format & version areas
    auto drawFormat = [&](int mask) {
        uint32_t bits = computeFormatBits(mask);
        for (int i = 0; i <= 5; ++i) setFunc(8, i, (bits >> i) & 1U);
        setFunc(8, 7, (bits >> 6) & 1U);
        setFunc(8, 8, (bits >> 7) & 1U);
        setFunc(7, 8, (bits >> 8) & 1U);
        for (int i = 9; i < 15; ++i) setFunc(14 - i, 8, (bits >> i) & 1U);
        for (int i = 0; i < 8; ++i) setFunc(size - 1 - i, 8, (bits >> i) & 1U);
        for (int i = 8; i < 15; ++i) setFunc(8, size - 15 + i, (bits >> i) & 1U);
        setFunc(8, size - 8, true);
    };
    drawFormat(0);

    if (ver >= 7) {
        uint32_t vbits = computeVersionBits(ver);
        for (int i = 0; i < 18; ++i) {
            bool bit = (vbits >> i) & 1U;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            setFunc(a, b, bit);
            setFunc(b, a, bit);
        }
    }

    // Place data bits in zigzag
    int bitIdx = 0;
    int totalBits = static_cast<int>(codewords.size()) * 8;
    for (int right = size - 1; right >= 1; right -= 2) {
        if (right == 6) right = 5;
        for (int vert = 0; vert < size; ++vert) {
            for (int j = 0; j < 2; ++j) {
                int x = right - j;
                bool upward = (((right + 1) & 2) == 0);
                int y = upward ? (size - 1 - vert) : vert;
                if (!isFunc[y * size + x]) {
                    bool bit = false;
                    if (bitIdx < totalBits) {
                        bit = ((codewords[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1U) != 0;
                        bitIdx++;
                    }
                    // Apply mask 0: (x + y) % 2 == 0
                    if ((x + y) % 2 == 0) bit = !bit;
                    mod[y * size + x] = bit ? 1 : 0;
                }
            }
        }
    }

    outSize = size;
    outModules = std::move(mod);
    return true;
}

} // namespace

QrCodeItem::QrCodeItem(QQuickItem *parent) : QQuickPaintedItem(parent) {
    setAntialiasing(false);
}

void QrCodeItem::setPayload(const QString &p) {
    if (m_payload == p) return;
    m_payload = p;
    regenerate();
    emit payloadChanged();
    update();
}

void QrCodeItem::setForeground(const QColor &c) {
    if (m_fg == c) return;
    m_fg = c;
    emit colorsChanged();
    update();
}

void QrCodeItem::setBackground(const QColor &c) {
    if (m_bg == c) return;
    m_bg = c;
    emit colorsChanged();
    update();
}

void QrCodeItem::regenerate() {
    m_size = 0;
    m_modules.clear();
    if (m_payload.isEmpty()) return;
    encodeQr(m_payload.toUtf8(), m_size, m_modules);
}

void QrCodeItem::paint(QPainter *painter) {
    painter->fillRect(boundingRect(), m_bg);
    if (m_size <= 0 || m_modules.empty()) return;

    const int quiet = 2;
    const int total = m_size + quiet * 2;
    const qreal side = std::min(width(), height());
    const qreal cell = side / total;
    const qreal ox = (width() - side) * 0.5;
    const qreal oy = (height() - side) * 0.5;

    painter->setPen(Qt::NoPen);
    painter->setBrush(m_fg);
    for (int y = 0; y < m_size; ++y) {
        for (int x = 0; x < m_size; ++x) {
            if (m_modules[y * m_size + x]) {
                QRectF r(ox + (x + quiet) * cell, oy + (y + quiet) * cell, cell + 0.35, cell + 0.35);
                painter->drawRect(r);
            }
        }
    }
}
