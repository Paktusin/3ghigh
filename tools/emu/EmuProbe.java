// Проба: исполнить функцию MMI3GApplication эмулятором p-code Ghidra (SH4).
// Аргументы скрипта: <адрес функции hex> [r4 r5 r6 r7 hex] ; лимит шагов 200000.
// Внешние вызовы (PLT / EXTERNAL) не исполняются: возврат r0=0 и печать адреса.
import ghidra.app.emulator.EmulatorHelper;
import ghidra.app.script.GhidraScript;
import ghidra.program.model.address.Address;
import java.math.BigInteger;
import java.util.*;

public class EmuProbe extends GhidraScript {
  @Override
  public void run() throws Exception {
    String[] a = getScriptArgs();
    Address fn = toAddr(Long.parseLong(a[0], 16));
    EmulatorHelper emu = new EmulatorHelper(currentProgram);
    long STACK = 0x7f000000L, RET = 0x7ff00000L;
    emu.writeRegister("r15", STACK);
    emu.writeRegister("pr", RET);
    String[] regs = {"r4", "r5", "r6", "r7"};
    for (int i = 1; i < a.length && i <= 4; i++) emu.writeRegister(regs[i - 1], Long.parseLong(a[i], 16));
    emu.writeRegister("pc", fn.getOffset());
    long ext0 = 0x09dab000L, ext1 = 0x09dac000L;
    Map<Long, Integer> calls = new TreeMap<>();
    int steps = 0;
    while (steps < 200000) {
      long pc = emu.readRegister("pc").longValue();
      if (pc == RET) { println("возврат: r0=0x" + emu.readRegister("r0").toString(16) + " шагов " + steps); break; }
      boolean ext = (pc >= ext0 && pc < ext1) || getFunctionAt(toAddr(pc)) != null && getFunctionAt(toAddr(pc)).isThunk();
      if (ext) {
        calls.merge(pc, 1, Integer::sum);
        emu.writeRegister("r0", 0);
        emu.writeRegister("pc", emu.readRegister("pr"));
        continue;
      }
      if (!emu.step(monitor)) { println("стоп на 0x" + Long.toHexString(pc) + ": " + emu.getLastError()); break; }
      steps++;
    }
    if (steps >= 200000) println("лимит шагов, pc=0x" + emu.readRegister("pc").toString(16));
    for (var e : calls.entrySet()) {
      var f = getFunctionAt(toAddr(e.getKey()));
      println("внешний вызов 0x" + Long.toHexString(e.getKey()) + " " + (f == null ? "?" : f.getName()) + " ×" + e.getValue());
    }
    emu.dispose();
  }
}
