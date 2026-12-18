// C# oracle for eratw-vm-exec Real -> string output.
//
// Semantic anchor: reference/emuera-skia-4.981 Term.cs SingleFloatTerm.ToString() => fValue.ToString()
// (invoked for PRINT/PRINTV/PRINTFORM float operands); the call uses the thread CurrentCulture and
// .NET's default "G" shortest-roundtrip double formatting. This program calls double.ToString() with
// NO arguments under an explicitly set CultureInfo.CurrentCulture, once per culture, and records the
// resulting UTF-16 code units as hex so the Rust test never has to retype or trust a literal.
//
// Usage: DoubleFmtOracle <out.tsv>
using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

internal static class Program
{
    private static double Bits(ulong b) => BitConverter.Int64BitsToDouble(unchecked((long)b));

    private static int Main(string[] args)
    {
        if (args.Length != 1)
        {
            Console.Error.WriteLine("usage: DoubleFmtOracle <out.tsv>");
            return 2;
        }

        var inv = CultureInfo.InvariantCulture;
        var cases = new List<(string Name, double Value)>();

        void Add(string name, double v) => cases.Add((name, v));

        // Required cases named by WAVE-18-K0-EXEC-M3C.
        Add("one", 1.0);
        Add("neg_zero", Bits(0x8000_0000_0000_0000UL));
        Add("zero", 0.0);
        Add("pow1e15", 1e15);
        Add("pow1e16", 1e16);
        Add("pow1e-4", 0.0001);
        Add("pow1e-5", 0.00001);
        Add("nan", double.NaN);
        Add("pos_inf", double.PositiveInfinity);
        Add("neg_inf", double.NegativeInfinity);
        Add("third", 1.0 / 3.0);
        Add("two_half", 2.5);

        // Additional edge coverage around the .NET general-format layout rules.
        Add("neg_nan", Bits(0xFFF8_0000_0000_0000UL));
        Add("neg_one", -1.0);
        Add("neg_third", -1.0 / 3.0);
        Add("neg_two_half", -2.5);
        Add("neg_zero_inf", double.NegativeInfinity);
        Add("epsilon_subnormal", Bits(0x0000_0000_0000_0001UL));
        Add("neg_epsilon_subnormal", Bits(0x8000_0000_0000_0001UL));
        Add("max_subnormal", Bits(0x000F_FFFF_FFFF_FFFFUL));
        Add("min_normal", Bits(0x0010_0000_0000_0000UL));
        Add("max_finite", Bits(0x7FEF_FFFF_FFFF_FFFFUL));
        Add("neg_max_finite", Bits(0xFFEF_FFFF_FFFF_FFFFUL));
        Add("min_normal_neg", Bits(0x8010_0000_0000_0000UL));
        Add("tenth", 0.1);
        Add("fifth", 0.2);
        Add("three_tenths", 0.3);
        Add("0_1_plus_0_2", 0.1 + 0.2);
        Add("one_seventh", 1.0 / 7.0);
        Add("two_thirds", 2.0 / 3.0);
        Add("sqrt2", Math.Sqrt(2.0));
        Add("sqrt3", Math.Sqrt(3.0));
        Add("pi", Math.PI);
        Add("e", Math.E);
        Add("hundred", 100.0);
        Add("one_and_half", 1.5);
        Add("one_and_quarter", 1.25);
        Add("123_456", 123.456);
        Add("neg_123_456", -123.456);
        Add("two_pow_53", 9007199254740992.0);
        Add("two_pow_53_plus_1", 9007199254740993.0);
        Add("two_pow_52", 4503599627370496.0);
        Add("digits15", 123456789012345.0);
        Add("digits16", 1234567890123456.0);
        Add("digits17", 12345678901234567.0);
        Add("near_1e15_below", 999999999999999.9);
        Add("one_e15_minus_eps", 999999999999999.0);
        Add("one_point_5e15", 1.5e15);
        Add("one_point_234567890123456e15", 1.234567890123456e15);
        Add("fixed_1e-4", 0.0001);
        Add("fixed_9_999999999999999e-5", 9.999999999999999e-5);
        Add("fixed_1_0000000000000002e-4", 1.0000000000000002e-4);
        Add("fixed_1e-3", 0.001);
        Add("fixed_0_000123", 0.000123);
        Add("fixed_0_0000123", 0.0000123);
        Add("fixed_0_000001", 0.000001);
        Add("fixed_0_00009999999999999999", 0.00009999999999999999);
        Add("exp_minus5_1234", 1.234e-5);
        Add("exp_minus4_1234", 1.234e-4);
        Add("one_e20", 1e20);
        Add("one_point_234567890123456e20", 1.234567890123456e20);
        Add("one_e21", 1e21);
        Add("one_e-300", 1e-300);
        Add("one_e300", 1e300);
        Add("one_e-308", 1e-308);
        Add("one_e-320", 1e-320);
        Add("four_point_9e-324", 4.9e-324);
        Add("two_point_2250738585072014e-308", 2.2250738585072014e-308);
        Add("one_point_7976931348623157e308", 1.7976931348623157e308);

        for (int k = -323; k <= 308; k++)
        {
            Add($"pow10_{k}", double.Parse("1e" + k.ToString(CultureInfo.InvariantCulture), NumberStyles.Float, inv));
        }

        // Deterministic pseudo-random bit patterns (xorshift64*), fixed seed for reproducibility.
        ulong state = 0x9E3779B97F4A7C15UL;
        for (int i = 0; i < 2048; i++)
        {
            state ^= state >> 12;
            state ^= state << 25;
            state ^= state >> 27;
            ulong r = unchecked(state * 2685821657736338717UL);
            Add($"rand_{i:D4}", Bits(r));
        }

        var cultures = new (string Id, CultureInfo Culture)[]
        {
            ("inv", CultureInfo.InvariantCulture),
            ("en_us", CultureInfo.GetCultureInfo("en-US")),
            ("ja_jp", CultureInfo.GetCultureInfo("ja-JP")),
            ("zh_cn", CultureInfo.GetCultureInfo("zh-CN")),
        };

        var sb = new StringBuilder();
        var originalCulture = CultureInfo.CurrentCulture;
        try
        {
            foreach (var (cultureId, culture) in cultures)
            {
                CultureInfo.CurrentCulture = culture;
                foreach (var (name, value) in cases)
                {
                    // Mirrors C# `fValue.ToString()`: no format, no provider -> CurrentCulture.
                    string text = value.ToString();
                    string hex = Convert.ToHexString(Encoding.Unicode.GetBytes(text));
                    sb.Append(name).Append('\t')
                        .Append(BitConverter.DoubleToInt64Bits(value).ToString("X16", CultureInfo.InvariantCulture))
                        .Append('\t').Append(cultureId).Append('\t')
                        .Append(hex).Append('\n');
                }
            }
        }
        finally
        {
            CultureInfo.CurrentCulture = originalCulture;
        }

        var header = new StringBuilder();
        header.Append("# double-format vectors v1\n");
        header.Append("# generator: eratw-vm-exec/tests/oracle/double_fmt (C# double.ToString() with no args, CurrentCulture set per row)\n");
        header.Append("# runtime: ").Append(RuntimeInformation.FrameworkDescription).Append('\n');
        header.Append("# host CurrentCulture: ").Append(originalCulture.Name).Append('\n');
        header.Append("# columns: name<TAB>bits_hex<TAB>culture<TAB>utf16le_hex\n");

        using (var w = new StreamWriter(args[0], false, new UTF8Encoding(false)))
        {
            w.Write(header.ToString());
            w.Write(sb.ToString());
        }
        Console.WriteLine($"wrote {args[0]}: cases={cases.Count} cultures={cultures.Length} rows={cases.Count * cultures.Length}");
        foreach (var (name, value) in cases)
        {
            if (name is "one" or "neg_zero" or "pow1e15" or "pow1e16" or "pow1e-4" or "pow1e-5" or "nan" or "pos_inf" or "neg_inf" or "third" or "two_half")
            {
                CultureInfo.CurrentCulture = inv;
                Console.WriteLine($"{name}\t{BitConverter.DoubleToInt64Bits(value):X16}\t{value.ToString()}");
            }
        }
        return 0;
    }
}
