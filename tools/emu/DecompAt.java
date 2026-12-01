// Декомпилировать функцию по адресу, создав её, если Ghidra не создал (проект не сохраняется).
// Аргументы: <адрес hex> [<адрес hex> ...]
import ghidra.app.cmd.disassemble.DisassembleCommand;
import ghidra.app.cmd.function.CreateFunctionCmd;
import ghidra.app.decompiler.*;
import ghidra.app.script.GhidraScript;
import ghidra.program.model.address.*;
import ghidra.program.model.listing.Function;
public class DecompAt extends GhidraScript {
  public void run() throws Exception {
    DecompInterface di = new DecompInterface(); di.openProgram(currentProgram);
    int tx = currentProgram.startTransaction("decomp");
    for (String s : getScriptArgs()) {
      Address a = toAddr(Long.parseLong(s, 16));
      Function f = getFunctionAt(a);
      if (f == null) {
        new DisassembleCommand(a, null, true).applyTo(currentProgram, monitor);
        new CreateFunctionCmd(a).applyTo(currentProgram, monitor);
        f = getFunctionAt(a);
      }
      if (f == null) { println("нет функции " + a); continue; }
      DecompileResults r = di.decompileFunction(f, 120, monitor);
      println("===== " + a + "\n" + (r.decompileCompleted() ? r.getDecompiledFunction().getC() : r.getErrorMessage()));
    }
    currentProgram.endTransaction(tx, false);
  }
}
